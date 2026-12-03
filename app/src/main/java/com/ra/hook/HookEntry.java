package com.ra.hook;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 智学网英语听说专练 hook 模块 v2
 * <p>
 * 1) 进程内读 View 树（不需要无障碍 / 不需要前台可见）
 * 2) 后台点击：直接对 View 调 performClick()
 * 3) 后台朗读：系统 TTS 合成英文语音 → MediaPlayer 播放（麦克风采集）
 * 4) 指令通道：注册广播 com.ra.hook.CMD，从 adb am broadcast 下发
 * <p>
 * 指令（adb shell am broadcast -a com.ra.hook.CMD --es cmd "xxx"）：
 * state              打印关键控件状态
 * dump               打印整棵 View 树
 * click:&lt;id&gt;         按资源 id 名称点击
 * clicktext:&lt;文本&gt;   按文本点击
 * tts:&lt;英文文本&gt;     合成并播放
 * stop               停止播放
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "RAHook";
    private static final String TARGET = "com.iflytek.elpmobile.smartlearning";
    private static final String MODULE = "com.ra.hook";
    private static final String ACTION = "com.ra.hook.CMD";
    private static final String RESULT_ACTION = "com.ra.hook.RESULT";
    private static final String HOST_PKG = "com.readingkit.assistant";

    private static final List<Activity> ACTS = new ArrayList<>();
    private static Handler MAIN;

    /** 类在 zygote fork 阶段就被加载，此时 Looper 还没建立，必须懒加载 */
    private static synchronized Handler main() {
        if (MAIN == null) {
            MAIN = new Handler(Looper.getMainLooper());
        }
        return MAIN;
    }

    private static Context APP;
    private static BroadcastReceiver receiver;
    private static volatile HookEntry INSTANCE;
    private static volatile ClassLoader HOST_CL;
    private static String lastCmd = "";
    private static long lastCmdAt = 0;
    private static boolean hookDone;
    private static int rdCnt;
    private static volatile byte[] pcmData;
    private static volatile int pcmPos;
    private static volatile boolean injectOn;
    private static volatile boolean tailDone;
    private static volatile long lastInjectAt = 0L;
    private static int injCnt;
    private static volatile boolean oneShot;
    private static final int TTS_TYPE = 2;
    private static final java.util.HashSet<String> failedWords = new java.util.HashSet<String>();
    private static volatile int seriesLeft = 0;
    private static final ThreadLocal<byte[]> INTENT_PCM = new ThreadLocal<byte[]>();
    private static TextToSpeech tts;
    private static boolean ttsReady;
    private static String pendingText;
    private static MediaPlayer player;

    private static void log(String s) {
        Log.i(TAG, s);
        try {
            XposedBridge.log("[RAHook] " + s);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        INSTANCE = this;
        HOST_CL = lp.classLoader;
        if (!TARGET.equals(lp.packageName)) return;
        log("==== loaded into " + lp.packageName + " proc=" + lp.processName);

        hookAudioRecord();
        hookApplication();
        hookActivity();
        hookKeepAlive();
        hookWebViewPause();
    }

    /* ---------------- AudioRecord（诊断用，智学网实际走原生录音） ---------------- */

    private void hookAudioRecord() {
        try {
            XposedHelpers.findAndHookMethod(AudioRecord.class, "startRecording", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    log("AudioRecord.startRecording() CALLED *");
                }
            });
            log("hook AudioRecord.startRecording OK");
        } catch (Throwable t) {
            log("hook startRecording FAIL: " + t);
        }
        try {
            XposedBridge.hookAllConstructors(AudioRecord.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    StringBuilder b = new StringBuilder("AREC ctor");
                    for (Object o : param.args) b.append(" ").append(o);
                    log(b.toString());
                }
            });
            log("hook AudioRecord ctor OK");
        } catch (Throwable t) {
            log("hook ctor FAIL: " + t);
        }
        try {
            XposedBridge.hookAllMethods(AudioRecord.class, "read", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    rdCnt++;
                    int ret = -1;
                    if (param.getResult() instanceof Integer) ret = (Integer) param.getResult();
                    if (rdCnt <= 6 || rdCnt % 200 == 0) {
                        String a0 = (param.args.length > 0 && param.args[0] != null)
                                ? param.args[0].getClass().getSimpleName() : "null";
                        StringBuilder b = new StringBuilder();
                        b.append("READ#").append(rdCnt).append(" ret=").append(ret)
                                .append(" arg0=").append(a0).append(" nargs=").append(param.args.length);
                        if (param.args.length >= 3 && param.args[2] instanceof Integer)
                            b.append(" size=").append(param.args[2]);
                        log(b.toString());
                    }
                    if (injectOn && pcmData != null && ret > 0
                            && param.args.length > 0 && param.args[0] instanceof byte[]) {
                        byte[] dst = (byte[]) param.args[0];
                        int off = (param.args.length > 1 && param.args[1] instanceof Integer)
                                ? (Integer) param.args[1] : 0;
                        int len = Math.min(ret, dst.length - off);
                        // 节流：16k*2ch 每 1280 字节 ≈ 40ms。若两次写入间隔过短，
                        // 说明是本帧被多个 read 重载重复回调，必须丢弃，否则音频被快放。
                        long now = android.os.SystemClock.elapsedRealtime();
                        int minGap = Math.max(1, (len * 1000) / (16000 * 2) - 8);
                        if (now - lastInjectAt >= minGap) {
                            lastInjectAt = now;
                            if (len > 0) writePcm(dst, off, len);
                        }
                    }
                }
            });
            log("hook AudioRecord.read ALL OK");
        } catch (Throwable t) {
            log("hook read FAIL: " + t);
        }
        try {
            XposedBridge.hookAllMethods(AudioRecord.class, "setCallback", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    log("AREC setCallback CALLED -> callback mode");
                }
            });
            log("hook AudioRecord.setCallback OK");
        } catch (Throwable t) {
            log("hook setCallback FAIL: " + t);
        }
    }

    private static synchronized void writePcm(byte[] dst, int off, int len) {
        byte[] src = pcmData;
        if (src == null || src.length < 2) return;
        int p = pcmPos;
        if (p < 0 || p > src.length) p = 0;
        int n = 0;
        while (n < len && p < src.length) {
            int c = Math.min(len - n, src.length - p);
            System.arraycopy(src, p, dst, off + n, c);
            n += c;
            p += c;
        }
        if (n < len) {
            // 音频已放完，剩余部分补静音，绝不循环重放
            java.util.Arrays.fill(dst, off + n, off + len, (byte) 0);
        }
        pcmPos = p;
        if (p >= src.length && !tailDone) {
            tailDone = true;
            log("INJECT done used=" + p + "/" + src.length);
        }
        injCnt++;
        if (injCnt <= 3 || injCnt % 200 == 0)
            log("INJECT#" + injCnt + " len=" + len + " pos=" + p + "/" + src.length);
    }

    /* ---------------- Application / 广播通道 ---------------- */

    private void hookApplication() {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                APP = (Application) param.thisObject;
                                log("Application.onCreate, ctx ready");
                                registerReceiver();
                                startSocketServer();
                                loadNative();
                            } catch (Throwable t) {
                                log("app hook err " + t);
                            }
                        }
                    });
            log("hook Application.onCreate OK");
        } catch (Throwable t) {
            log("hook Application FAIL: " + t);
        }
    }
    /* ---------------- 原生库 ---------------- */
    private static boolean nativeLoaded;

private void loadNative() {
        if (nativeLoaded) return;
        String cls = String.valueOf(HookEntry.class.getClassLoader());
        log("NATIVE cl=" + cls);
        java.util.List<String> cs = new java.util.ArrayList<String>();
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("/data/app/[^\"\\]]*\\.apk").matcher(cls);
            if (m.find()) {
                String apk = m.group();
                log("NATIVE apk=" + apk);
                try {
                    java.io.File ld = new java.io.File(new java.io.File(new File(apk).getParentFile(), "lib/arm64"), "libshadowhook.so");
                    if (ld.exists()) { System.load(ld.getAbsolutePath()); log("NATIVE shadowhook preload ok"); }
                    else log("NATIVE shadowhook so missing at " + ld);
                } catch (Throwable t) { log("NATIVE shadowhook preload miss: " + t); }
                cs.add(apk + "!/lib/arm64-v8a/librahook.so");
                File base = new File(apk).getParentFile();
                cs.add(new File(new File(base, "lib/arm64"), "librahook.so").getAbsolutePath());
            }
        } catch (Throwable t) {
            log("NATIVE parse fail: " + t);
        }
        cs.add("/data/local/tmp/librahook.so");
        try {
            log("NATIVE try loadLibrary rahook");
            System.loadLibrary("rahook");
            nativeLoaded = true;
            log("NATIVE loaded(lib) ping=" + Native.ping());
            return;
        } catch (Throwable t) {
            log("NATIVE lib miss: " + t);
        }
        for (String c : cs) {
            try {
                log("NATIVE try " + c);
                System.load(c);
                nativeLoaded = true;
                log("NATIVE loaded ping=" + Native.ping());
                return;
            } catch (Throwable t) {
                log("NATIVE miss: " + c + " -> " + t);
            }
        }
        log("NATIVE load FAIL: all candidates failed");
    }

    private static android.content.pm.ApplicationInfo moduleAi() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method gp = at.getDeclaredMethod("getPackageManager");
            gp.setAccessible(true);
            Object pm = gp.invoke(null);
            if (pm != null) {
                for (java.lang.reflect.Method m : pm.getClass().getMethods()) {
                    if (!"getApplicationInfo".equals(m.getName())) continue;
                    Class<?>[] pt = m.getParameterTypes();
                    Object r = null;
                    try {
                        if (pt.length == 3 && pt[0] == String.class && pt[1] == long.class && pt[2] == int.class) {
                            r = m.invoke(pm, MODULE, 0L, 0);
                        } else if (pt.length == 3 && pt[0] == String.class && pt[1] == int.class && pt[2] == int.class) {
                            r = m.invoke(pm, MODULE, 0, 0);
                        } else continue;
                    } catch (Throwable ignore) { continue; }
                    if (r instanceof android.content.pm.ApplicationInfo) return (android.content.pm.ApplicationInfo) r;
                }
                log("NATIVE ipm returned nothing");
            }
        } catch (Throwable t) {
            log("NATIVE ipm fail: " + t);
        }
        return null;
    }
    private void ensureHooks() {
        if (!nativeLoaded || hookDone) return;
        try {
            String s = Native.hooks();
            log("HOOKS2 " + s);
            if (s != null && !s.contains("miss") && !s.contains("unavailable")) hookDone = true;
        } catch (Throwable t) {
            log("HOOKS fail: " + t);
        }
    }

    /* ---------------- 本地 socket 通道（绕过 ColorOS 广播冻结） ---------------- */
    private static volatile java.net.ServerSocket sockSrv = null;

    private static void startSocketServer() {
        if (sockSrv != null) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    // 抽象命名空间，无需文件权限；只有同 uid 或 root 能连
                    java.net.ServerSocket ss = new java.net.ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new java.net.InetSocketAddress(
                            java.net.InetAddress.getByName("127.0.0.1"), 27518));
                    sockSrv = ss;
                    log("SOCK listening 127.0.0.1:27518");
                    while (true) {
                        final java.net.Socket s = ss.accept();
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    s.setSoTimeout(20000);
                                    java.io.BufferedReader br = new java.io.BufferedReader(
                                            new java.io.InputStreamReader(s.getInputStream(), "UTF-8"));
                                    java.io.BufferedWriter bw = new java.io.BufferedWriter(
                                            new java.io.OutputStreamWriter(s.getOutputStream(), "UTF-8"));
                                    String line;
                                    while ((line = br.readLine()) != null) {
                                        line = line.trim();
                                        if (line.isEmpty()) continue;
                                        log("SOCK <<" + line + ">>");
                                        try {
                                            if (INSTANCE != null) INSTANCE.dispatch(line);
                                        } catch (Throwable e) {
                                            log("SOCK dispatch fail " + e);
                                        }
                                        bw.write("OK " + line);
                                        bw.newLine();
                                        bw.flush();
                                    }
                                    s.close();
                                } catch (Throwable e) {
                                    try { s.close(); } catch (Throwable ignored) {}
                                }
                            }
                        }, "ra-sock-conn").start();
                    }
                } catch (Throwable e) {
                    log("SOCK fail " + e);
                }
            }
        }, "ra-sock").start();
    }

    private void registerReceiver() {
        if (receiver != null || APP == null) return;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String cmd = intent.getStringExtra("cmd");
                if (cmd == null) return;
                long now = System.currentTimeMillis();
                if (cmd.equals(lastCmd) && now - lastCmdAt < 300) {
                    log("CMD dup ignored <<" + cmd + ">>");
                    return;
                }
                lastCmd = cmd;
                lastCmdAt = now;
                log("CMD <<" + cmd + ">>");
                INTENT_PCM.set(intent.getByteArrayExtra("pcm"));
                try {
                    dispatch(cmd);
                } finally {
                    INTENT_PCM.remove();
                }
            }
        };
        IntentFilter f = new IntentFilter(ACTION);
        try {
            APP.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            APP.registerReceiver(receiver, f);
        }
        log("broadcast receiver registered on " + ACTION);
    }

    private void dispatch(final String cmd) {
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    if (cmd.equals("pcm")) {
                        byte[] b = INTENT_PCM.get();
                        if (b != null) {
                            pcmData = b;
                            pcmPos = 0;
                            injectOn = true;
                            reply("pcm loaded " + b.length + " bytes, inject=on");
                        } else {
                            reply("pcm: no byte[] extra");
                        }
                    } else if (cmd.startsWith("pcmfile:")) {
                        String fn = cmd.substring(8);
                        try {
                            java.io.File f = new java.io.File(APP.getFilesDir(), fn);
                            byte[] b = new byte[(int) f.length()];
                            java.io.FileInputStream in = new java.io.FileInputStream(f);
                            int n = 0;
                            while (n < b.length) {
                                int r = in.read(b, n, b.length - n);
                                if (r <= 0) break;
                                n += r;
                            }
                            in.close();
                            pcmData = b;
                            pcmPos = 0;
                            injectOn = true;
                            reply("pcmfile " + fn + " " + b.length + "B inject=on");
                            log("PCMFILE loaded " + f + " " + b.length);
                        } catch (Throwable th) {
                            reply("pcmfile fail: " + th);
                        }
                    } else if (cmd.equals("inject:on")) {
                        injectOn = true;
                        reply("inject on");
                    } else if (cmd.equals("inject:off")) {
                        injectOn = false;
                        reply("inject off");
                    } else if (cmd.startsWith("keepbg")) {
                        keepBg = !cmd.contains("off");
                        reply("keepbg=" + keepBg);
                    } else if (cmd.equals("prev")) {
                        navPrev();
                    } else if (cmd.equals("nav")) {
                        final boolean ok = navToWordPractice();
                        reply(ok ? "nav ok" : "nav fail");
                    } else if (cmd.equals("autoall")) {
                        seriesLeft = -1;
                        reply("auto start until end");
                        autoOne(0);
                    } else if (cmd.startsWith("auto")) {
                        try {
                            seriesLeft = cmd.length() > 4 ? Integer.parseInt(cmd.substring(4)) : 0;
                        } catch (Throwable ignored) {
                            seriesLeft = 0;
                        }
                        reply("auto start series=" + seriesLeft);
                        autoOne(0);
                    } else if (cmd.equals("dump")) {
                        dumpAll();
                        reply("dump done");
                    } else if (cmd.equals("hooks")) {
                        hookDone = false;
                        ensureHooks();
                        reply("hooks: " + Native.stats());
                    } else if (cmd.equals("stats")) {
                        reply("stats: " + Native.stats());
                    } else if (cmd.equals("state")) {
                        reply(stateText());
                    } else if (cmd.startsWith("click:")) {
                        String id = cmd.substring(6).trim();
                        doClickId(id);
                        reply("click " + id + " sent");
                    } else if (cmd.startsWith("clicktext:")) {
                        String tx = cmd.substring(10).trim();
                        doClickText(tx);
                        reply("clicktext " + tx + " sent");
                    } else if (cmd.startsWith("tts:")) {
                        String say = cmd.substring(4).trim();
                        speak(say);
                        reply("tts " + say);
                    } else if (cmd.equals("stop")) {
                        stopPlay();
                        reply("stopped");
                    } else {
                        reply("unknown cmd: " + cmd);
                    }
                } catch (Throwable t) {
                    log("cmd error: " + t);
                    reply("error: " + t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            main().post(r);
        }
    }

    private static void reply(String s) {
        log("REPLY " + s);
        try {
            if (APP == null) return;
            Intent i = new Intent(RESULT_ACTION);
            i.setPackage(HOST_PKG);
            i.putExtra("text", s == null ? "" : s);
            APP.sendBroadcast(i);
        } catch (Throwable t) {
            log("reply fail: " + t);
        }
    }

    /* ---------------- Activity 追踪 ---------------- */

    /* ---------------- 后台保活：阻止 H5/WebView 因 onPause 停止 ---------------- */
    private static volatile boolean keepBg = false;

    /* ---------------- WebView 保活：后台时不让 H5 计时器停摆 ---------------- */
    private void hookWebViewPause() {
        try {
            XposedHelpers.findAndHookMethod("android.webkit.WebView", HOST_CL,
                    "onPause", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (keepBg) {
                                log("SKIP WebView.onPause");
                                param.setResult(null);
                            }
                        }
                    });
            log("hook WebView.onPause OK");
        } catch (Throwable e) {
            log("hook WebView.onPause fail " + e);
        }
        try {
            XposedHelpers.findAndHookMethod("android.webkit.WebView", HOST_CL,
                    "pauseTimers", new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (keepBg) {
                                log("SKIP WebView.pauseTimers");
                                param.setResult(null);
                            }
                        }
                    });
            log("hook WebView.pauseTimers OK");
        } catch (Throwable e) {
            log("hook WebView.pauseTimers fail " + e);
        }
    }

    private void hookKeepAlive() {
        try {
            // 1) Activity.onPause / onStop：keepBg 时直接跳过，让 H5 计时器和
            //    录音/上传逻辑继续保持运行状态
            XposedBridge.hookAllMethods(Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (keepBg) {
                        log("SKIP onPause " + ((Activity) param.thisObject).getClass().getSimpleName());
                        param.setResult(null);
                    }
                }
            });
            XposedBridge.hookAllMethods(Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (keepBg) {
                        log("SKIP onStop " + ((Activity) param.thisObject).getClass().getSimpleName());
                        param.setResult(null);
                    }
                }
            });
            log("hookKeepAlive OK");
        } catch (Throwable e) {
            log("hookKeepAlive fail " + e);
        }
    }

    private void hookActivity() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Activity a = (Activity) param.thisObject;
                            synchronized (ACTS) {
                                if (!ACTS.contains(a)) ACTS.add(a);
                            }
                            if (APP == null) {
                                try {
                                    APP = a.getApplicationContext();
                                    registerReceiver();
                                } catch (Throwable ignored) {
                                }
                            }
                            log("onResume: " + a.getClass().getName());
                            ensureHooks();
                        }
                    });
            log("hook Activity.onResume OK");
        } catch (Throwable t) {
            log("hook onResume FAIL: " + t);
        }
    }

    private static List<Activity> snapshot() {
        synchronized (ACTS) {
            return new ArrayList<>(ACTS);
        }
    }

    /* ---------------- 点击 ---------------- */

    private View findById(Activity act, String wantId) {
        View decor = act.getWindow() == null ? null : act.getWindow().getDecorView();
        if (decor == null) return null;
        return findByIdIn(decor, wantId, act);
    }

    private View findByIdIn(View v, String wantId, Activity act) {
        try {
            int id = v.getId();
            if (id != View.NO_ID) {
                String name;
                try {
                    name = act.getResources().getResourceEntryName(id);
                } catch (Throwable t) {
                    name = "";
                }
                if (wantId.equals(name)) return v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View r = findByIdIn(g.getChildAt(i), wantId, act);
                    if (r != null) return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private View findByTextIn(View v, String want, Activity act) {
        try {
            if (v instanceof TextView) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) {
                    String t = cs.toString().trim();
                    if (t.equals(want) || t.contains(want)) return v;
                }
            }
            CharSequence cd = v.getContentDescription();
            if (cd != null && cd.toString().contains(want)) return v;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View r = findByTextIn(g.getChildAt(i), want, act);
                    if (r != null) return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean clickUp(View v) {
        for (int i = 0; i < 6 && v != null; i++) {
            if (v.isClickable() && v.getVisibility() == View.VISIBLE) {
                return v.performClick();
            }
            if (!(v.getParent() instanceof View)) break;
            v = (View) v.getParent();
        }
        return false;
    }

    private void doClickId(String idName) {
        for (Activity a : snapshot()) {
            View v = findById(a, idName);
            if (v != null) {
                boolean ok = clickUp(v);
                log("CLICK id=" + idName + " ok=" + ok + " act=" + a.getClass().getSimpleName());
                return;
            }
        }
        log("CLICK id=" + idName + " NOT FOUND");
    }

    private void doClickText(String text) {
        for (Activity a : snapshot()) {
            View decor = a.getWindow() == null ? null : a.getWindow().getDecorView();
            if (decor == null) continue;
            View v = findByTextIn(decor, text, a);
            if (v != null) {
                boolean ok = clickUp(v);
                log("CLICK text=" + text + " ok=" + ok + " act=" + a.getClass().getSimpleName());
                return;
            }
        }
        log("CLICK text=" + text + " NOT FOUND");
    }

        /* ================= 自动单题流程（取词 → 有道美音 → 解码 → 单次注入 → 判分） ================= */

    private static String findWordText() {
        // 优先只看当前聚焦的界面，避免读到上一个页面的陈旧控件
        String cur = findWordIn(true);
        if (cur != null) return cur;
        return findWordIn(false);
    }

    private static String findWordIn(boolean focusedOnly) {
        String best = null;
        float bestSize = -1;
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                if (focusedOnly && !a.hasWindowFocus()) continue;
                View root = a.getWindow().getDecorView();
                ArrayList<View> all = new ArrayList<View>();
                collect(root, all);
                for (View v : all) {
                    if (!(v instanceof TextView)) continue;
                    String s = ((TextView) v).getText() == null ? "" : ((TextView) v).getText().toString().trim();
                    if (s.length() < 2 || s.length() > 40) continue;
                    if (!s.matches("[A-Za-z][A-Za-z .'\\-]*")) continue;
                    if (s.equals("Excellent")) continue;
                    float sz = ((TextView) v).getTextSize();
                    if (sz > bestSize) {
                        bestSize = sz;
                        best = s;
                    }
                }
            }
        } catch (Throwable t) {
            log("findWord fail " + t);
        }
        return best;
    }

    private static View findViewByText(String text) {
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                ArrayList<View> all = new ArrayList<View>();
                collect(a.getWindow().getDecorView(), all);
                for (View v : all) {
                    if (v instanceof TextView) {
                        CharSequence c = ((TextView) v).getText();
                        if (c != null && c.toString().contains(text)) return v;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void collect(View v, ArrayList<View> out) {
        out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    /** 在进程内直接派发一次点击（等效手指点按），用于自绘/不可点击控件 */
    private static boolean tapView(final View v) {
        if (v == null) return false;
        try {
            Runnable r = new Runnable() {
                @Override
                public void run() {
                    try {
                        int[] loc = new int[2];
                        v.getLocationOnScreen(loc);
                        float x = loc[0] + v.getWidth() / 2f;
                        float y = loc[1] + v.getHeight() / 2f;
                        long t = android.os.SystemClock.uptimeMillis();
                        android.view.MotionEvent d = android.view.MotionEvent.obtain(t, t,
                                android.view.MotionEvent.ACTION_DOWN, x, y, 0);
                        android.view.MotionEvent u = android.view.MotionEvent.obtain(t, t + 60,
                                android.view.MotionEvent.ACTION_UP, x, y, 0);
                        v.dispatchTouchEvent(d);
                        v.dispatchTouchEvent(u);
                        d.recycle();
                        u.recycle();
                    } catch (Throwable t) {
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) r.run();
            else main().post(r);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean tapByText(String text) {
        View v = findViewByText(text);
        if (v == null) return false;
        // 优先：屏幕绝对坐标点击（不管节点 clickable 与否都能生效）
        try {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            int cx = loc[0] + v.getWidth() / 2;
            int cy = loc[1] + v.getHeight() / 2;
            if (v.getWidth() > 0 && v.getHeight() > 0) {
                boolean ok1 = tapAt(cx, cy);
                // 有些卡片要连父层一起点，二次尝试父容器中心
                View par = (v.getParent() instanceof View) ? (View) v.getParent() : null;
                if (par != null && par.getWidth() > 0 && par.getHeight() > 0) {
                    int[] pl = new int[2];
                    par.getLocationOnScreen(pl);
                    tapAt(pl[0] + par.getWidth() / 2, pl[1] + par.getHeight() / 2);
                }
                if (ok1) {
                    log("TAPBYTEXT " + text + " @" + cx + "," + cy);
                    return true;
                }
            }
        } catch (Throwable e) {
            log("TAPBYTEXT coord fail " + e);
        }
        // 兜底：原有 View 触摸
        View target = v;
        try {
            if (v.getParent() instanceof View) target = (View) v.getParent();
        } catch (Throwable ignored) {
        }
        if (tapView(v) && target != v) tapView(target);
        return true;
    }

    private static boolean clickById(String idName) {
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                int id = a.getResources().getIdentifier(idName, "id", a.getPackageName());
                if (id == 0) continue;
                final View v = a.findViewById(id);
                if (v == null) continue;
                if (!tapView(v)) v.performClick();
                log("FLOW tap id=" + idName + " act=" + a.getClass().getSimpleName());
                return true;
            }
        } catch (Throwable t) {
            log("FLOW tap id fail " + t);
        }
        return false;
    }

    /** 读取当前判分档位（优秀/良好/合格/待合格） */
    private static String readGrade() {
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                ArrayList<View> all = new ArrayList<View>();
                collect(a.getWindow().getDecorView(), all);
                for (View v : all) {
                    if (!(v instanceof TextView)) continue;
                    String s = ((TextView) v).getText() == null ? "" : ((TextView) v).getText().toString();
                    if (s.contains("优秀") || s.contains("良好") || s.contains("合格")
                            || s.contains("待合格") || s.contains("不合格")) {
                        return s.trim();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 取音频 → 解码成 16k mono 16bit PCM */
    private static byte[] fetchPcm(String word) {
        try {
            // 1) 本地缓存命中直接返回
            File cacheDir = new File(APP.getFilesDir(), "ra_pcm");
            if (!cacheDir.exists()) cacheDir.mkdirs();
            File cacheFile = new File(cacheDir, md5(word) + ".pcm");
            if (cacheFile.exists() && cacheFile.length() > 2000) {
                byte[] hit = readAll(new java.io.FileInputStream(cacheFile));
                log("FLOW cache hit " + word + " " + hit.length);
                return hit;
            }

            // 2) 失败记忆，避免反复重试
            if (failedWords.contains(word)) {
                log("FLOW skip failed " + word);
                return null;
            }

            // 3) 智能选源：短语/长句不走有道（它只有单词）
            boolean isPhrase = word.indexOf(' ') >= 0 || word.length() > 18;
            String yU = "https://dict.youdao.com/dictvoice?audio=" + enc(word) + "&type=2";
            String yU2 = "https://dict.youdao.com/dictvoice?audio=" + enc(word) + "&type=1";
            String bd = "https://fanyi.baidu.com/gettts?lan=en&text=" + enc(word)
                    + "&spd=3&source=web";
            String[][] srcs = isPhrase
                    ? new String[][]{{bd, "https://fanyi.baidu.com/"}, {yU, null}, {yU2, null}}
                    : new String[][]{{yU, null}, {yU2, null}, {bd, "https://fanyi.baidu.com/"}};

            for (int k = 0; k < srcs.length; k++) {
                byte[] pcm = tryFetch(srcs[k][0], srcs[k][1], word, k);
                if (pcm != null && pcm.length > 2000) {
                    pcm = padPcm(pcm);
                    try {
                        java.io.FileOutputStream fo = new java.io.FileOutputStream(cacheFile);
                        fo.write(pcm);
                        fo.close();
                    } catch (Throwable ignored) {
                    }
                    return pcm;
                }
            }
            failedWords.add(word);
            return null;
        } catch (Throwable t) {
            log("FLOW fetchPcm err " + t);
            return null;
        }
    }

    private static byte[] padPcm(byte[] pcm) {
        int pad = (2560 - (pcm.length % 2560)) % 2560;
        if (pad == 0) return pcm;
        byte[] q = new byte[pcm.length + pad];
        System.arraycopy(pcm, 0, q, 0, pcm.length);
        return q;
    }

    private static String md5(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return "x" + Math.abs(s.hashCode());
        }
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static byte[] tryFetch(String url, String referer, String word, int idx) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(6000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (referer != null) c.setRequestProperty("Referer", referer);
            int code = c.getResponseCode();
            if (code != 200) {
                log("FLOW src" + idx + " http " + code + " for " + word);
                c.disconnect();
                return null;
            }
            byte[] mp3 = readAll(c.getInputStream());
            c.disconnect();
            if (mp3 == null || mp3.length < 1000) {
                log("FLOW src" + idx + " empty " + word);
                return null;
            }
            File f = new File(APP.getCacheDir(), "ra_tts_" + idx + ".mp3");
            java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
            fo.write(mp3);
            fo.close();
            byte[] pcm = decode16k(f);
            log("FLOW src" + idx + " pcm " + word + " mp3=" + mp3.length
                    + " pcm=" + (pcm == null ? 0 : pcm.length));
            return pcm;
        } catch (Throwable t) {
            log("FLOW src" + idx + " fail " + t);
            return null;
        }
    }

    private static byte[] readAll(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        int n;
        while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        in.close();
        return bo.toByteArray();
    }

    /** 用 MediaExtractor + MediaCodec 解码，并线性重采样到 16000Hz 单声道 */
    private static byte[] decode16k(File f) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        android.media.MediaCodec codec = null;
        try {
            ex.setDataSource(f.getAbsolutePath());
            int ti = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat mf = ex.getTrackFormat(i);
                String mime = mf.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    ti = i;
                    break;
                }
            }
            if (ti < 0) return null;
            ex.selectTrack(ti);
            android.media.MediaFormat fmt = ex.getTrackFormat(ti);
            int sampleRate = fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE);
            int channels = fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT);
            String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
            codec = android.media.MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();
            java.io.ByteArrayOutputStream pcmOut = new java.io.ByteArrayOutputStream();
            android.media.MediaCodec.BufferInfo bi = new android.media.MediaCodec.BufferInfo();
            boolean eos = false;
            while (!eos) {
                int inIdx = codec.dequeueInputBuffer(10000);
                if (inIdx >= 0) {
                    java.nio.ByteBuffer ib = codec.getInputBuffer(inIdx);
                    int sz = ex.readSampleData(ib, 0);
                    if (sz < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0,
                                android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    } else {
                        codec.queueInputBuffer(inIdx, 0, sz, ex.getSampleTime(), 0);
                        ex.advance();
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(bi, 10000);
                if (outIdx >= 0) {
                    java.nio.ByteBuffer ob = codec.getOutputBuffer(outIdx);
                    if (bi.size > 0 && ob != null) {
                        byte[] chunk = new byte[bi.size];
                        ob.position(bi.offset);
                        ob.get(chunk, 0, bi.size);
                        pcmOut.write(chunk, 0, chunk.length);
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((bi.flags & android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            codec.stop();
            codec.release();
            codec = null;
            ex.release();
            return to16kMono(pcmOut.toByteArray(), sampleRate, channels);
        } catch (Throwable t) {
            log("FLOW decode fail " + t);
            try {
                if (codec != null) codec.release();
            } catch (Throwable ignored) {
            }
            try {
                ex.release();
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    private static byte[] to16kMono(byte[] pcm, int sampleRate, int channels) {
        int frames = pcm.length / (2 * channels);
        if (frames <= 0) return null;
        short[] mono = new short[frames];
        for (int i = 0; i < frames; i++) {
            int sum = 0;
            for (int c = 0; c < channels; c++) {
                int idx = (i * channels + c) * 2;
                sum += (short) (((pcm[idx + 1] & 0xFF) << 8) | (pcm[idx] & 0xFF));
            }
            mono[i] = (short) (sum / channels);
        }
        int outFrames = (int) ((long) frames * 16000 / sampleRate);
        byte[] out = new byte[outFrames * 2];
        for (int i = 0; i < outFrames; i++) {
            int srcPos = (int) ((long) i * sampleRate / 16000);
            if (srcPos >= frames) srcPos = frames - 1;
            short s = mono[srcPos];
            out[i * 2] = (byte) (s & 0xFF);
            out[i * 2 + 1] = (byte) ((s >> 8) & 0xFF);
        }
        return out;
    }

    /** 自动完成当前这一题（在后台线程执行） */
    /** 从任意界面导航到「单词跟读」作答页 */
    private static boolean navToWordPractice() {
        for (int round = 0; round < 4; round++) {
            if (findWordText() != null) {
                reply("nav already in word page");
                return true;
            }
            boolean tz = false;
            for (int k = 0; k < 3 && !tz; k++) {
                tz = tapByText("在线作业");
                if (!tz) sleepMs(800);
            }
            reply("nav online=" + tz + " acts=" + ACTS.size());
            if (tz) {
                sleepMs(6000);
                if (tapByText("作答")) reply("nav tap da");
                else reply("nav da not found");
                sleepMs(7000);
                if (tapByText("单词练习")) {
                    reply("nav tap danci");
                    sleepMs(4000);
                }
                if (tapByText("去作答") || tapAt(540, 2274)) {
                    reply("nav tap quzuoda");
                    sleepMs(9000);
                }
            } else if (tapByText("去作答") || tapAt(540, 2274)) {
                reply("nav tap quzuoda2");
                sleepMs(9000);
            } else {
                reply("nav: no anchor");
                return false;
            }
            if (findWordText() != null) {
                reply("nav reached word page");
                return true;
            }
        }
        reply("nav failed");
        return false;
    }

    private static void sleepMs(int ms) {
        try {
            Thread.sleep(ms);
        } catch (Throwable ignored) {
        }
    }

    /** 点「上一题」 */
    private static void navPrev() {
        for (int i = 0; i < 3; i++) {
            if (tapByText("上一题") || tapAt(285, 2274)) {
                reply("prev ok");
                sleepMs(1800);
                return;
            }
            sleepMs(400);
        }
        reply("prev fail");
    }

    private static boolean tapAt(final int x, final int y) {
        // 第一优先：有窗口焦点的 Activity
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                if (!a.hasWindowFocus()) continue;
                View root = a.getWindow().getDecorView();
                if (dispatchTap(root, x, y)) return true;
            }
        } catch (Throwable t) {
            log("tapAt focus fail " + t);
        }
        // 第二优先：没有焦点也照样派发（后台时靠这条）
        try {
            for (Activity a : new ArrayList<Activity>(ACTS)) {
                if (a.isFinishing()) continue;
                View root = a.getWindow().getDecorView();
                if (dispatchTap(root, x, y)) {
                    log("tapAt Nofocus ok " + a.getClass().getSimpleName());
                    return true;
                }
            }
        } catch (Throwable t) {
            log("tapAt nofocus fail " + t);
        }
        return false;
    }

    private static boolean dispatchTap(View root, int x, int y) {
        try {
            long now = android.os.SystemClock.uptimeMillis();
            android.view.MotionEvent d = android.view.MotionEvent.obtain(now, now, 0, x, y, 0);
            android.view.MotionEvent u = android.view.MotionEvent.obtain(now, now + 60, 1, x, y, 0);
            boolean r1 = root.dispatchTouchEvent(d);
            boolean r2 = root.dispatchTouchEvent(u);
            d.recycle();
            u.recycle();
            return r1 || r2;
        } catch (Throwable e) {
            return false;
        }
    }

    private static void waitWordChange(String oldWord, int timeoutMs) {
        int waited = 0;
        while (waited < timeoutMs) {
            try {
                Thread.sleep(400);
            } catch (Throwable ignored) {
            }
            waited += 400;
            String w = findWordText();
            if (w != null && !w.equals(oldWord)) {
                reply("auto page ready " + w);
                try {
                    Thread.sleep(900);
                } catch (Throwable ignored) {
                }
                return;
            }
        }
        reply("auto wait new word timeout");
        try {
            Thread.sleep(1500);
        } catch (Throwable ignored) {
        }
    }

    private static void autoOne(final int retry) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (retry > 0) {
                        Thread.sleep(600);
                        tapByText("点击重录");
                        Thread.sleep(700);
                    }
                    String word = findWordText();
                    if (word == null) {
                        reply("auto: no word, section end");
                        seriesLeft = 0;
                        return;
                    }
                    reply("auto word=" + word);
                    byte[] pcm = fetchPcm(word);
                    if (pcm == null) {
                        reply("auto: pcm fail, skip " + word);
                        if (seriesLeft < 0) {
                            Thread.sleep(300);
                            tapByText("下一题");
                            waitWordChange(word, 12000);
                            autoOne(0);
                            return;
                        }
                        return;
                    }
                    pcmData = pcm;
                    pcmPos = 0;
                    tailDone = false;
                    oneShot = true;
                    injectOn = true;
                    if (!clickById("iv_record")) {
                        reply("auto: record btn missing");
                        return;
                    }
                    // 轮询：一直等到模块把整段音频都写完（tailDone）
                    int waited = 0;
                    while (waited < 8000 && !tailDone) {
                        Thread.sleep(40);
                        waited += 40;
                    }
                    // 关键：此时 injectOn 仍为 true，writePcm 会把后续全部填静音，
                    // 真实麦克风一个字节都进不来。先点结束录音，再有关闭注入。
                    boolean stopped = false;
                    for (int i = 0; i < 3 && !stopped; i++) {
                        stopped = tapByText("点击波纹，结束录音");
                        if (!stopped) Thread.sleep(120);
                    }
                    Thread.sleep(250);   // 让「结束」真正生效后再放开
                    injectOn = false;
                    if (!stopped) {
                        reply("auto: stop btn missing");
                    }
                    String grade = null;
                    for (int i = 0; i < 40 && grade == null; i++) {
                        Thread.sleep(250);
                        grade = readGrade();
                    }
                    reply("auto grade=" + grade);
                    if (grade != null && grade.contains("待合格") && retry < 2) {
                        Thread.sleep(1200);
                        autoOne(retry + 1);
                        return;
                    }
                    Thread.sleep(400);
                    tapByText("下一题");
                    reply("auto next");
                    waitWordChange(word, 12000);
                    if (seriesLeft > 0 || seriesLeft < 0) {
                        if (seriesLeft > 0) seriesLeft--;
                        reply("auto series left=" + (seriesLeft < 0 ? "until-end" : seriesLeft));
                        Thread.sleep(400);
                        autoOne(0);
                    }
                } catch (Throwable t) {
                    reply("auto err " + t);
                }
            }
        }, "ra-auto").start();
    }


    /* ---------------- TTS 播放 ---------------- */

    private void ensureTts() {
        if (tts != null) return;
        if (APP == null) {
            log("tts: app context null");
            return;
        }
        tts = new TextToSpeech(APP, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                if (status == TextToSpeech.SUCCESS) {
                    int r = tts.setLanguage(Locale.US);
                    ttsReady = true;
                    log("TTS ready lang=" + r + " engine=" + tts.getDefaultEngine());
                    if (pendingText != null) {
                        String t = pendingText;
                        pendingText = null;
                        synth(t);
                    }
                } else {
                    log("TTS init FAIL status=" + status);
                }
            }
        });
    }

    private void speak(String text) {
        if (text.isEmpty()) return;
        ensureTts();
        if (!ttsReady) {
            pendingText = text;
            log("TTS not ready, queued <<" + text + ">>");
            return;
        }
        synth(text);
    }

    private void synth(final String text) {
        try {
            File f = new File(APP.getCacheDir(), "ra_tts.wav");
            if (f.exists()) f.delete();
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String id) {
                }

                @Override
                public void onDone(String id) {
                    log("TTS synth done <<" + text + ">>");
                    playFile(new File(APP.getCacheDir(), "ra_tts.wav"));
                }

                @Override
                public void onError(String id) {
                    log("TTS synth error " + id);
                }
            });
            int r = tts.synthesizeToFile(text, null, f, "ra");
            log("TTS synth start r=" + r + " <<" + text + ">>");
        } catch (Throwable t) {
            log("TTS synth except " + t);
        }
    }

    private void playFile(File f) {
        try {
            if (!f.exists() || f.length() < 100) {
                log("play: file missing/short " + f.length());
                return;
            }
            stopPlay();
            AudioManager am = (AudioManager) APP.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0);
                log("volume max=" + max + " cur=" + am.getStreamVolume(AudioManager.STREAM_MUSIC));
            }
            player = new MediaPlayer();
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    log("PLAY done " + mp.getDuration() + "ms");
                }
            });
            player.start();
            log("PLAY start " + f.length() + "B " + player.getDuration() + "ms");
        } catch (Throwable t) {
            log("play error " + t);
        }
    }

    private void stopPlay() {
        try {
            if (player != null) {
                player.stop();
                player.release();
                player = null;
                log("PLAY stopped");
            }
        } catch (Throwable t) {
            log("stop err " + t);
        }
    }

    /* ---------------- 状态 / 树 ---------------- */

    private static final String[] KEYS = {
            "tv_record_tooltip", "iv_record", "tv_evaluate_text", "tv_next_question",
            "layout_record", "layout_recording", "tv_word", "text_content",
            "tv_speech_main_word_content", "tv_speech_main_word_qualified",
            "tv_speech_main_do_word", "tv_speech_main_do_work"
    };

    private String stateText() {
        StringBuilder sb = new StringBuilder();
        List<Activity> snap = snapshot();
        sb.append("activities=").append(snap.size());
        for (Activity a : snap) {
            View decor = a.getWindow() == null ? null : a.getWindow().getDecorView();
            if (decor == null) continue;
            String act = a.getClass().getSimpleName();
            for (String k : KEYS) {
                View v = findById(a, k);
                if (v == null) continue;
                Object txt = "";
                if (v instanceof TextView) {
                    CharSequence cs = ((TextView) v).getText();
                    txt = cs == null ? "" : cs.toString();
                }
                sb.append("\n").append(act).append(' ').append(k)
                        .append(" [").append(v.getVisibility() == View.VISIBLE ? "V" : "h")
                        .append("] <<").append(txt).append(">>");
            }
        }
        return sb.toString();
    }

    private void logState() {
        String st = stateText();
        log("=== STATE");
        for (String line : st.split("\n")) log("S " + line);
    }

    private void dumpAll() {
        List<Activity> snap = snapshot();
        log("=== DUMP activities=" + snap.size());
        for (int i = 0; i < snap.size(); i++) {
            Activity a = snap.get(i);
            View decor = a.getWindow() == null ? null : a.getWindow().getDecorView();
            if (decor == null) continue;
            List<String> out = new ArrayList<>();
            walk(decor, 0, out, a);
            log("--- #" + i + " " + a.getClass().getName() + " nodes=" + out.size());
            int lim = Math.min(out.size(), 200);
            for (int k = 0; k < lim; k++) log("T " + out.get(k));
        }
    }

    private void walk(View v, int depth, List<String> out, Activity act) {
        if (v == null || depth > 40 || out.size() > 600) return;
        try {
            String cls = v.getClass().getSimpleName();
            String text = "";
            if (v instanceof TextView) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) text = cs.toString();
            }
            if (text.isEmpty()) {
                CharSequence cd = v.getContentDescription();
                if (cd != null) text = cd.toString();
            }
            String idName = "";
            int id = v.getId();
            if (id != View.NO_ID) {
                try {
                    idName = act.getResources().getResourceEntryName(id);
                } catch (Throwable t) {
                    idName = "#" + id;
                }
            }
            int vis = v.getVisibility();
            if (!text.isEmpty() || !idName.isEmpty()) {
                String s = pad(depth) + cls + "#" + idName + (vis == View.VISIBLE ? "[V]" : "[h]");
                if (!text.isEmpty()) {
                    s += " <<" + (text.length() > 40 ? text.substring(0, 40) : text) + ">>";
                }
                out.add(s);
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                int n = g.getChildCount();
                for (int i = 0; i < n; i++) walk(g.getChildAt(i), depth + 1, out, act);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String pad(int d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d; i++) sb.append("  ");
        return sb.toString();
    }
}