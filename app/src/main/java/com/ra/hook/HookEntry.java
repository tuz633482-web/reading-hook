package com.ra.hook;

import android.app.Activity;
import android.app.Application;
import android.media.AudioRecord;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 智学网 hook 验证模块 v1
 * 1) 进程内读 View 树（不需要无障碍 / 不需要前台可见）
 * 2) hook AudioRecord.startRecording / read（后台朗读的前提）
 */
public class HookEntry implements IXposedHookLoadPackage {

    private static final String TAG = "RAHook";
    private static final String TARGET = "com.iflytek.elpmobile.smartlearning";

    private static final List<Activity> ACTS = new ArrayList<>();
    private static Handler MAIN;

    /** 类在 zygote fork 阶段就被加载，此时 Looper 还没建立，必须懒加载 */
    private static synchronized Handler main() {
        if (MAIN == null) {
            MAIN = new Handler(Looper.getMainLooper());
        }
        return MAIN;
    }
    private static int dumpRound = 0;
    private static boolean dumpStarted = false;
    private static int readCount = 0;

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
        hookActivity();
    }

    /* ---------------- AudioRecord ---------------- */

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
            XposedBridge.hookAllMethods(AudioRecord.class, "read", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (readCount < 12) {
                        readCount++;
                        log("AudioRecord.read -> " + param.getResult() + " (call #" + readCount + ")");
                    } else if (readCount == 12) {
                        readCount++;
                        log("AudioRecord.read STREAMING *");
                    }
                }
            });
            log("hook AudioRecord.read OK");
        } catch (Throwable t) {
            log("hook AudioRecord.read FAIL: " + t);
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
                            log("onResume: " + a.getClass().getName());
                            startDumpLoop();
                        }
                    });
            log("hook Activity.onResume OK");
        } catch (Throwable t) {
            log("hook onResume FAIL: " + t);
        }
    }

    private void startDumpLoop() {
        if (dumpStarted) return;
        dumpStarted = true;
        main().postDelayed(new Runnable() {
            @Override
            public void run() {
                dumpRound++;
                try {
                    dumpAll();
                } catch (Throwable t) {
                    log("dump error: " + t);
                }
                if (dumpRound < 40) {
                    main().postDelayed(this, 5000);
                }
            }
        }, 1500);
    }

    private void dumpAll() {
        List<Activity> snapshot;
        synchronized (ACTS) {
            snapshot = new ArrayList<>(ACTS);
        }
        log("=== dump #" + dumpRound + " activities=" + snapshot.size());
        for (int i = 0; i < snapshot.size(); i++) {
            Activity a = snapshot.get(i);
            String name = a.getClass().getName();
            View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
            if (decor == null) {
                log("--- #" + i + " " + name + " decor=null");
                continue;
            }
            List<String> out = new ArrayList<>();
            walk(decor, 0, out, a);
            log("--- #" + i + " " + name + " nodes=" + out.size());
            int lim = Math.min(out.size(), 120);
            for (int k = 0; k < lim; k++) {
                log("T " + out.get(k));
            }
            for (int k = 0; k < out.size(); k++) {
                String L = out.get(k);
                if (L.contains("tv_record_tooltip") || L.contains("iv_record")
                        || L.contains("tv_evaluate_text") || L.contains("tv_next_question")
                        || L.contains("layout_record")) {
                    log("HIT " + L);
                }
            }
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
                for (int i = 0; i < n; i++) {
                    walk(g.getChildAt(i), depth + 1, out, act);
                }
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