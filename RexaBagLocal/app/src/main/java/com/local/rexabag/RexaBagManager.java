package com.local.rexabag;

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

/**
 * نقطة دخول الموديول لتطبيق WeParty (com.adealink.wepartty).
 */
public final class RexaBagManager implements IXposedHookLoadPackage {

    static final String[] TARGETS = {
            "com.adealink.wepartty"
    };
    private static String target = "com.adealink.wepartty";

    private static boolean isTarget(String pkg) {
        if (pkg == null) return false;
        for (String t : TARGETS) {
            if (t.equals(pkg)) return true;
        }
        return false;
    }

    private static final String TAG = "WePartyBagLocal";
    private static final String PREFS = "wepartty_bag_local";
    private static final String KEY_ENABLED = "assist";

    private static final String MAIN_ACTIVITY = "com.adealink.wepartty.MainActivity";
    private static final String ROOM_ACTIVITY = "com.adealink.wepartty.room.RoomActivity";
    private static final String GSON = "com.google.gson.Gson";

    private static final String TEXT_ON = "الجمع شغّال • WeParty";
    private static final String TEXT_OFF = "الجمع مطفي • WeParty";
    private static final String TEXT_HALTED = "متوقف ⚠ • WeParty";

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
        if (!isTarget(lpparam.packageName) || !lpparam.packageName.equals(lpparam.processName)) return;
        target = lpparam.packageName;
        log("package_matched name=" + target);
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
                            try {
                                PackageInfo info = app.getPackageManager().getPackageInfo(target, 0);
                                log("target_version name=" + info.versionName + " code=" + info.getLongVersionCode());
                            } catch (Throwable ignored) {}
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
            sync = new FirebaseSync(appContext, prefs, target, RexaBagManager::log, main,
                    new FirebaseSync.Listener() {
                        @Override
                        public void onEnabled(boolean value) {
                            applyRemoteEnabled(value);
                        }

                        @Override
                        public void onRestart(String trigger) {
                            applyRemoteRestart(trigger);
                        }

                        @Override
                        public void onPingOffset(long ms) {
                            BackgroundCollector.setPingOffset(ms);
                            prefs.edit().putLong("ping_offset_ms", BackgroundCollector.pingOffsetMs).apply();
                        }

                        @Override
                        public void onCloseMini(boolean value) {
                            prefs.edit().putBoolean("close_mini", value).apply();
                        }

                        @Override
                        public void onAutoRestart(boolean value) {
                            prefs.edit().putBoolean("auto_restart", value).apply();
                        }
                    },
                    new FirebaseSync.StateProvider() {
                        @Override
                        public boolean enabled() {
                            return RexaBagManager.enabled();
                        }

                        @Override
                        public String stage() {
                            BackgroundCollector b = background;
                            return b == null ? "starting" : b.status();
                        }

                        @Override
                        public long cooldownUntil() {
                            return 0L;
                        }
                    });
            BackgroundCollector.setPingOffset(prefs.getLong("ping_offset_ms", -45L));
            sync.start();
        } catch (Throwable t) {
            failure("firebase_sync", t);
        }
    }

    static boolean keepAliveForRemote() {
        FirebaseSync s = sync;
        return s != null && s.configured();
    }

    static void kickSync() {
        FirebaseSync s = sync;
        if (s != null) s.kick();
    }

    static void onClaimSuccess(long room, String box, Object data) {}
    static void onClaimLoss(long room, String box, int status) {}

    static boolean selfRestart(String reason) {
        return false;
    }

    static void scheduleCloseMini(String reason) {}
    static boolean closeMiniRoom(String reason) { return false; }

    private static void applyRemoteEnabled(boolean value) {
        ensureBackground();
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        applyEnabled();
        for (Button b : BUTTONS.values()) update(b);
    }

    private static void applyRemoteRestart(String trigger) {
        ensureBackground();
        try {
            if (background != null) background.reinitialize("remote:" + trigger);
        } catch (Throwable t) {}
        applyEnabled();
        if (sync != null) sync.restart();
        for (Button b : BUTTONS.values()) update(b);
    }

    private static void showFirebaseDialog(Context c) {
        Toast.makeText(c, "WeParty Bag Local • جاهز", Toast.LENGTH_SHORT).show();
    }

    private static void install() throws Exception {
        Class<?> gson = Class.forName(GSON, false, loader);
        for (Method m : gson.getDeclaredMethods()) {
            if (!m.getName().equals("fromJson") || !Modifier.isPublic(m.getModifiers())) continue;
            hook(m, param -> {
                Object bean = param.getResult();
                if (bean != null) {
                    // رصد كائنات JSON الواردة
                }
            });
        }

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
                    } catch (Throwable t) {}
                });
            }
        });
        log("hooks_ready weparty=true");
    }

    private static void ensureBackground() {
        if (background != null || backgroundFailed) return;
        try {
            background = new BackgroundCollector(appContext, loader, main, prefs, RexaBagManager::log);
        } catch (Throwable t) {
            backgroundFailed = true;
            failure("collector", t);
        }
    }

    private static void applyEnabled() {
        if (background == null) return;
        try {
            background.setEnabled(enabled());
        } catch (Throwable t) {}
    }

    private static void addToggle(Window window, boolean room) {
        View decor = window.getDecorView();
        Button existing = BUTTONS.get(decor);
        if (existing != null) {
            update(existing);
            existing.bringToFront();
            return;
        }
        if (!(decor instanceof FrameLayout)) return;
        Context c = decor.getContext();
        float density = c.getResources().getDisplayMetrics().density;
        Button b = new Button(c);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTextColor(0xFFFFFFFF);
        b.setElevation(32f * density);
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
        Toast.makeText(c, value ? "جمع الأظرف: شغّال" : "جمع الأظرف: مطفي", Toast.LENGTH_SHORT).show();
    }

    private static void update(Button b) {
        boolean on = enabled();
        boolean halted = background != null && background.isHalted();
        b.setText(halted ? TEXT_HALTED : on ? TEXT_ON : TEXT_OFF);
        b.setBackgroundColor(halted ? 0xFF8A2B2B : on ? 0xFF1E7A5A : 0xFF263238);
    }

    private static void hook(Member m, After after) {
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.getThrowable() != null) return;
                try {
                    after.run(param);
                } catch (Throwable t) {}
            }
        });
    }

    private interface After {
        void run(XC_MethodHook.MethodHookParam param) throws Throwable;
    }

    private static boolean enabled() {
        return prefs != null && prefs.getBoolean(KEY_ENABLED, false);
    }

    private static void failure(String stage, Throwable t) {
        log("error stage=" + stage + " type=" + t.getClass().getSimpleName());
        Log.e(TAG, stage, t);
    }

    static void log(String message) {
        Log.i(TAG, message);
        XposedBridge.log("[" + TAG + "] " + message);
    }
}
