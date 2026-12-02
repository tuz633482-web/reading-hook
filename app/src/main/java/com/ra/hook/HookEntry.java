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
    private static String lastCmd = "";
    private static long lastCmdAt = 0;
    private static boolean hookDone;
    private static int rdCnt;
    private static volatile byte[] pcmData;
    private static volatile int pcmPos;
    private static volatile boolean injectOn;
    private static int injCnt;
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
        if (!TARGET.equals(lp.packageName)) return;
        log("==== loaded into " + lp.packageName + " proc=" + lp.processName);

        hookAudioRecord();
        hookApplication();
        hookActivity();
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
                        if (len > 0) writePcm(dst, off, len);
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
        int p = pcmPos % src.length;
        int n = 0;
        while (n < len) {
            int c = Math.min(len - n, src.length - p);
            System.arraycopy(src, p, dst, off + n, c);
            n += c;
            p = (p + c) % src.length;
        }
        pcmPos = p;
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