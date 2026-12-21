package com.local.voicechatbag;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class VoiceChatBagManager implements IXposedHookLoadPackage {

    private static final String TARGET_PKG = "com.voicechat.live.group";
    private static final String TAG = "VoiceChatBagLocal";
    private static final String PREFS = "voicechat_bag_local";
    private static final String KEY_ENABLED = "assist";

    private static final String MAIN_ACTIVITY = "com.audio.ui.features.main.ui.MainActivity";
    private static final String ROOM_ACTIVITY = "com.audio.ui.audioroom.AudioRoomActivity";

    private static final String TEXT_ON = "الجمع شغّال • VoiceChat";
    private static final String TEXT_OFF = "الجمع مطفي • VoiceChat";

    private static final Map<View, Button> BUTTONS = new WeakHashMap<>();

    private static boolean initialized;
    private static boolean backgroundFailed;
    private static Context appContext;
    private static ClassLoader loader;
    private static Handler main;
    private static SharedPreferences prefs;
    private static BackgroundCollector background;
    private static FirebaseSync sync;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName) || !lpparam.packageName.equals(lpparam.processName)) return;
        log("package_matched name=" + TARGET_PKG);
        XposedHelpers.findAndHookMethod(Application.class.getName(), lpparam.classLoader, "attach",
                Context.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (initialized) return;
                        initialized = true;
                        Application app = (Application) param.thisObject;
                        try {
                            appContext = app;
                            loader = app.getClassLoader();
                            main = new Handler(Looper.getMainLooper());
                            prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                            startSync();
                            install();
                        } catch (Throwable t) {
                            failure("install", t);
                        }
                    }
                });
    }

    private static void startSync() {
        try {
            sync = new FirebaseSync(appContext, prefs, TARGET_PKG, VoiceChatBagManager::log, main,
                    new FirebaseSync.Listener() {
                        @Override
                        public void onEnabled(boolean value) {
                            prefs.edit().putBoolean(KEY_ENABLED, value).apply();
                            if (background != null) background.setEnabled(value);
                        }
                        @Override
                        public void onRestart(String trigger) {
                            if (background != null) background.reinitialize("remote:" + trigger);
                        }
                        @Override
                        public void onPingOffset(long ms) {}
                        @Override
                        public void onCloseMini(boolean value) {}
                        @Override
                        public void onAutoRestart(boolean value) {}
                    },
                    new FirebaseSync.StateProvider() {
                        @Override
                        public boolean enabled() { return enabled(); }
                        @Override
                        public String stage() { return background == null ? "idle" : background.status(); }
                        @Override
                        public long cooldownUntil() { return 0L; }
                    });
            sync.start();
        } catch (Throwable t) {
            failure("firebase_sync", t);
        }
    }

    private static void install() throws Exception {
        hook(Activity.class.getDeclaredMethod("onResume"), param -> {
            Activity activity = (Activity) param.thisObject;
            ensureBackground();
            applyEnabled();
            String name = activity.getClass().getName();
            if (MAIN_ACTIVITY.equals(name) || ROOM_ACTIVITY.equals(name)) {
                main.post(() -> {
                    if (activity.isFinishing()) return;
                    try {
                        addToggle(activity.getWindow(), ROOM_ACTIVITY.equals(name));
                    } catch (Throwable t) {
                        failure("toggle", t);
                    }
                });
            }
        });
        log("hooks_ready local=true");
    }

    private static void ensureBackground() {
        if (background != null || backgroundFailed) return;
        try {
            background = new BackgroundCollector(appContext, loader, main, prefs, VoiceChatBagManager::log);
            log("collector_ready");
        } catch (Throwable t) {
            backgroundFailed = true;
            failure("collector", t);
        }
    }

    private static void applyEnabled() {
        if (background == null) return;
        try {
            background.setEnabled(enabled());
        } catch (Throwable t) {
            failure("set_enabled", t);
        }
    }

    private static void addToggle(Window window, boolean room) {
        View decor = window.getDecorView();
        if (BUTTONS.containsKey(decor)) return;
        if (!(decor instanceof FrameLayout)) return;
        Context c = decor.getContext();
        float density = c.getResources().getDisplayMetrics().density;
        Button b = new Button(c);
        b.setTextSize(12f);
        b.setTextColor(0xFFFFFFFF);
        b.setOnClickListener(v -> toggle(v.getContext()));
        update(b);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = (int) ((room ? 110 : 48) * density);
        ((FrameLayout) decor).addView(b, lp);
        b.bringToFront();
        BUTTONS.put(decor, b);
    }

    private static void toggle(Context c) {
        ensureBackground();
        boolean value = !enabled();
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        applyEnabled();
        for (Button b : BUTTONS.values()) update(b);
        Toast.makeText(c, value ? "الجمع شغّال" : "الجمع مطفي", Toast.LENGTH_SHORT).show();
    }

    private static void update(Button b) {
        boolean on = enabled();
        b.setText(on ? TEXT_ON : TEXT_OFF);
        b.setBackgroundColor(on ? 0xFF1E7A5A : 0xFF263238);
    }

    private static boolean enabled() {
        return prefs != null && prefs.getBoolean(KEY_ENABLED, false);
    }

    private static void hook(Member m, After after) {
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.getThrowable() != null) return;
                try {
                    after.run(param);
                } catch (Throwable t) {
                    failure(m.getName(), t);
                }
            }
        });
    }

    private interface After {
        void run(XC_MethodHook.MethodHookParam param) throws Throwable;
    }

    private static void failure(String stage, Throwable t) {
        Log.e(TAG, stage, t);
        XposedBridge.log("[" + TAG + "] error stage=" + stage + " type=" + t.getClass().getSimpleName());
    }

    static void log(String message) {
        Log.i(TAG, message);
        XposedBridge.log("[" + TAG + "] " + message);
    }
}
