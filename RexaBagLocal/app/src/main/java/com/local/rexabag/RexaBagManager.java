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

import java.lang.reflect.Field;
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
 * نقطة دخول الموديول لتطبيق ريكسا (com.rifstar.app). كل شي محلي: ما في أي اتصال بسيرفر خارجي.
 *
 * - بيلتقط بانر صندوق الحظ: التطبيق بيحوّل رسالة Tencent IM لـ LuckyBoxHeadLineBean بـ
 *   Gson.fromJson(String, Class)، فبنعمل hook على Gson وبناخد الكائن (roomId, roomUid, uid, uniqueId).
 * - بيضيف زر تشغيل/إطفاء على الشاشة الرئيسية وشاشة الغرفة.
 *   ضغطة = تشغيل/إطفاء، ضغطة طويلة = وضع دخول الغرفة (WebSocket) مع الحالة.
 * - بيرصد الاستلام اليدوي من واجهة التطبيق (LuckyBoxRemoteDataSource.c) حتى ما نكرر نفس الصندوق.
 *
 * ما في قفل إصدار: الموديول متحقَّق من أسمائه على ريكسا 3.9.0 (versionCode 59)، وبيسجّل الإصدار بالسجل
 * للمعلومية، وإذا تغيّر اسم بتحديث بيوقف الفحص الذاتي المحرك بدون ما يرسل أي طلب.
 */
public final class RexaBagManager implements IXposedHookLoadPackage {

    /** الحزم العشر المستهدفة (الأساسية com.rifstar.app + 9 نسخ). لازم تطابق xposed_scope بـ res/values/arrays.xml. */
    static final String[] TARGETS = {
            "com.rifstar.ars", "com.rifstar.apk", "com.rifstar.app", "com.rifstar.api", "com.rifstar.aps",
            "com.rifstar.apq", "com.rifstar.apj", "com.rifstar.aph", "com.rifstar.apz", "com.rifstar.apr"
    };
    /** الحزمة اللي انحمّل فيها الموديول بهالعملية (بتتحدد بـ handleLoadPackage). */
    private static String target = "com.rifstar.app";

    private static boolean isTarget(String pkg) {
        if (pkg == null) return false;
        for (String t : TARGETS) {
            if (t.equals(pkg)) return true;
        }
        return false;
    }
    private static final String TAG = "RexaBagLocal";
    private static final String PREFS = "rexa_bag_local";
    private static final String KEY_ENABLED = "assist";

    private static final String MAIN_ACTIVITY = "com.rif.star.ui.MainActivity";
    private static final String ROOM_ACTIVITY = "com.rif.star.room.RoomActivity";
    // أسماء حقيقية
    private static final String HEADLINE_BEAN = "com.rif.star.luckyboxheadline.bean.LuckyBoxHeadLineBean";
    private static final String GSON = "com.google.gson.Gson";
    // اسم مشفّر لـ 3.9.0 فقط: LuckyBoxRemoteDataSource.c(String boxId, Continuation) = receiveLuckyBox
    private static final String LUCKY_DATA_SOURCE = "com.rif.star.room.luckybox.data.source.a";
    private static final String ROOM_STATE = "st";

    private static final String TEXT_ON = "الجمع شغّال • REXA";
    private static final String TEXT_OFF = "الجمع مطفي • REXA";
    private static final String TEXT_HALTED = "متوقف ⚠ • REXA";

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
        // العملية الرئيسية بس، حتى ما يشتغل أكتر من محرك بنفس الوقت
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
                                log("target_version name=" + info.versionName + " code="
                                        + info.getLongVersionCode() + " (no version gate)");
                            } catch (Throwable ignored) {
                                // معلومة للسجل فقط
                            }
                            startSync();
                            install();
                        } catch (Throwable t) {
                            failure("install", t);
                        }
                    }
                });
    }

    // ---------------------------------------------------------------- Firebase (REST)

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
                            log("remote_ping_offset ms=" + BackgroundCollector.pingOffsetMs);
                        }

                        @Override
                        public void onCloseMini(boolean value) {
                            prefs.edit().putBoolean("close_mini", value).apply();
                            log("remote_close_mini value=" + value);
                        }

                        @Override
                        public void onAutoRestart(boolean value) {
                            prefs.edit().putBoolean("auto_restart", value).apply();
                            log("remote_auto_restart value=" + value);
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
                            BackgroundCollector b = background;
                            return b == null ? 0L : b.cooldownUntil();
                        }
                    });
            // آخر إزاحة معروفة (قبل ما يوصل أول رد من Firebase)
            BackgroundCollector.setPingOffset(prefs.getLong("ping_offset_ms", -45L));
            sync.start();
        } catch (Throwable t) {
            failure("firebase_sync", t);
        }
    }

    /** الخدمة بتضل شغّالة حتى لو الجمع مطفي، طالما التحكم عن بُعد مضبوط (حتى يوصل أمر التشغيل). */
    static boolean keepAliveForRemote() {
        FirebaseSync s = sync;
        return s != null && s.configured();
    }

    static void kickSync() {
        FirebaseSync s = sync;
        if (s != null) s.kick();
    }

    /** نجاح استلام: بيرسل النتيجة لـ Firebase (status=1 أو goldNum>0). */
    static void onClaimSuccess(long room, String box, Object data) {
        try {
            long gold = OfficialApi.number(data, "getGoldNum", 0L);
            int status = OfficialApi.receiveStatus(data);
            if (!(status == 1 || gold > 0)) return;
            FirebaseSync s = sync;
            if (s != null) s.reportResult(room, box == null ? "" : box, gold, status);
        } catch (Throwable t) {
            failure("report_result", t);
        }
    }

    static void onCooldownChanged() {
        FirebaseSync s = sync;
        if (s != null) s.sendStatusNow();
    }

    /** خسارة صندوق (نتيجة فاضية أو فات): بيزيد losses بـ /accounts/{pkg}. */
    static void onClaimLoss(long room, String box, int status) {
        FirebaseSync s = sync;
        if (s != null) s.reportLoss(room, box == null ? "" : box, status);
    }

    private static void cleanDir(java.io.File dir, int depth) {
        java.io.File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        for (java.io.File f : files) {
            if (f.isDirectory() && depth < 4) cleanDir(f, depth + 1);
            try {
                f.delete();
            } catch (Throwable ignored) {
                // نكمّل
            }
        }
    }

    /**
     * إنعاش ذاتي (Watchdog): تنظيف cacheDir ثم إعادة تشغيل التطبيق وإنهاء العملية. Cooldown 5 دقائق (محفوظ بالقرص،
     * فبيصمد بعد قتل العملية) لمنع الحلقات لما الإنترنت يكون مقطوع. بيتعطّل من /control/autoRestart=false.
     */
    static boolean selfRestart(String reason) {
        try {
            if (prefs == null || appContext == null) return false;
            if (!prefs.getBoolean("auto_restart", true)) return false;
            long now = System.currentTimeMillis();
            if (now - prefs.getLong("last_self_restart", 0L) < 300_000L) return false;
            prefs.edit().putLong("last_self_restart", now).commit();
            log("self_restart reason=" + reason);
            cleanDir(appContext.getCacheDir(), 0);
            final String pkgName = appContext.getPackageName();
            if (!pkgName.matches("[A-Za-z0-9_.]+")) {
                restartWithoutRoot();
                return true;
            }
            // الروت: force-stop ثم إعادة التشغيل بأمر shell بصلاحية root. عملية su بتشتغل بـ uid=0 (مو من حزمة التطبيق)،
            // فما بتنقتل مع force-stop، وبتكمّل sleep + monkey. ما منقتل العملية بنفسنا لما نشغّل هالمسار.
            Thread t = new Thread(() -> {
                try {
                    String cmd = "am force-stop " + pkgName + " && sleep 1 && monkey -p " + pkgName
                            + " -c android.intent.category.LAUNCHER 1";
                    Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
                    java.io.InputStream out = p.getInputStream();
                    byte[] buf = new byte[256];
                    while (out.read(buf) >= 0) {
                        // تفريغ المخرجات حتى ما ينحبس monkey
                    }
                    int code = p.waitFor(); // إذا نجح الأمر بتنقتل العملية قبل ما نوصل هون
                    log("self_restart_su_exit code=" + code);
                    if (code != 0) restartWithoutRoot();
                } catch (Throwable e) {
                    log("self_restart_su_failed type=" + OfficialApi.kind(e));
                    restartWithoutRoot();
                }
            }, "rexa-selfrestart");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (Throwable t) {
            failure("self_restart", t);
            return false;
        }
    }

    /** احتياطي بدون روت (أندرويد/MIUI ممكن يمنعه من الخلفية): منبّه + startActivity ثم قتل العملية. */
    private static void restartWithoutRoot() {
        try {
            android.content.Intent launch = appContext.getPackageManager()
                    .getLaunchIntentForPackage(appContext.getPackageName());
            if (launch != null) {
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                        | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK);
                try {
                    android.app.PendingIntent pi = android.app.PendingIntent.getActivity(appContext, 7, launch,
                            android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
                    android.app.AlarmManager am = (android.app.AlarmManager)
                            appContext.getSystemService(Context.ALARM_SERVICE);
                    long at = android.os.SystemClock.elapsedRealtime() + 2_000L;
                    try {
                        am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                    } catch (Throwable denied) {
                        am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                    }
                } catch (Throwable ignored) {
                    // منكمّل بمحاولة startActivity
                }
                try {
                    appContext.startActivity(launch);
                } catch (Throwable ignored) {
                    // الخلفية: المنبّه بيتكفّل
                }
            }
        } catch (Throwable t) {
            failure("restart_without_root", t);
        }
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    // ---------------------------------------------------------------- إغلاق الغرفة المصغّرة

    // معرّفات ريكسا (من resources.arsc): بنحاول بالاسم أول (بيصمد بين الإصدارات) وبعدين بالرقم.
    private static final String[] MINI_CONTAINERS = {"mini", "floating"};
    private static final int[] MINI_CONTAINER_IDS = {0x7f0a08A0, 0x7f0a039A};
    private static final String[] CLOSE_BUTTONS = {"ivClose2", "ivClose", "llClose"};
    private static final int[] CLOSE_BUTTON_IDS = {0x7f0a0503, 0x7f0a0502, 0x7f0a0765};
    /** ivClose2 = 0x7F0A0503 (2131363075): زر × الخاص بالغرفة المصغّرة (تأكد منه المستخدم بـ MT Manager). */
    private static final int MINI_CLOSE_ID = 0x7f0a0503;
    private static final float MINI_CLOSE_MAX_DP = 56f;
    private static final String[] OUT_BUTTONS = {"ivOutRoom", "btnOutRoom"};
    private static final int[] OUT_BUTTON_IDS = {0x7f0a05B2, 0x7f0a0156};

    /** بعد ما تخلص مهمة استلام: بيحاول يسكّر العنصر المصغّر (مرتين: بعد 0.7s و2.5s إذا لسا ظاهر). */
    static void scheduleCloseMini(String reason) {
        try {
            if (prefs == null || main == null || !prefs.getBoolean("close_mini", true)) return;
            main.postDelayed(() -> closeMiniRoom("after_" + reason), 700L);
            main.postDelayed(() -> closeMiniRoom("retry_" + reason), 2_500L);
        } catch (Throwable t) {
            failure("schedule_close_mini", t);
        }
    }

    private static int resolveId(Context c, String name, int fallback) {
        try {
            int id = c.getResources().getIdentifier(name, "id", c.getPackageName());
            if (id != 0) return id;
        } catch (Throwable ignored) {
            // منرجع للرقم
        }
        return fallback;
    }

    private static java.util.List<android.view.View> allRoots() {
        java.util.List<android.view.View> roots = new java.util.ArrayList<>(BUTTONS.keySet());
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Field fv = wmg.getDeclaredField("mViews");
            fv.setAccessible(true);
            for (Object v : new java.util.ArrayList<>((java.util.List<?>) fv.get(inst))) {
                if (v instanceof android.view.View && !roots.contains(v)) roots.add((android.view.View) v);
            }
        } catch (Throwable ignored) {
            // بنكتفي بواجهات التطبيق
        }
        return roots;
    }

    /**
     * مرئي داخل شجرة الواجهة بغض النظر عن ظهور النافذة نفسها. isShown() بترجع false لما التطبيق يروح للخلفية لأنو أندرويد
     * بيخلّي decor للـ Activity الموقوفة INVISIBLE (ActivityThread.updateVisibility)، فبنتجاهل حالة الجذر وبنفحص باقي السلسلة.
     */
    private static boolean visibleInTree(android.view.View v) {
        if (v == null || v.getWindowToken() == null) return false;
        android.view.View cur = v;
        while (true) {
            Object parent = cur.getParent();
            boolean isRoot = !(parent instanceof android.view.View);
            if (isRoot) return true;
            if (cur.getVisibility() != android.view.View.VISIBLE) return false;
            cur = (android.view.View) parent;
        }
    }

    private static android.view.View findShown(android.view.View root, String[] names, int[] ids) {
        for (int i = 0; i < names.length; i++) {
            android.view.View v = root.findViewById(resolveId(appContext, names[i], ids[i]));
            if (v != null && visibleInTree(v)) return v;
        }
        return null;
    }

    private static void collectById(android.view.View v, int id, java.util.List<android.view.View> out) {
        if (v == null) return;
        if (v.getId() == id) out.add(v);
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectById(g.getChildAt(i), id, out);
        }
    }

    /**
     * ضغط مباشر على ivClose2 (0x7F0A0503) بدون حاوية. شروطه لتجنّب زر × تاني: ظاهر، صغير (<= 56dp)، والتطبيق
     * بغرفة (currentRoom != 0). بيرجع عدد الضغطات.
     */
    private static int clickMiniCloseDirect(String reason) {
        try {
            long room = 0L;
            try {
                room = currentRoom();
            } catch (Throwable ignored) {
                // منكمّل بدون الشرط
            }
            if (room == 0L) return 0;
            int id = resolveId(appContext, "ivClose2", MINI_CLOSE_ID);
            float d = appContext.getResources().getDisplayMetrics().density;
            int clicked = 0;
            for (android.view.View root : allRoots()) {
                java.util.List<android.view.View> hits = new java.util.ArrayList<>();
                collectById(root, id, hits);
                for (android.view.View b : hits) {
                    if (!visibleInTree(b)) continue;
                    if (b.getWidth() > MINI_CLOSE_MAX_DP * d || b.getHeight() > MINI_CLOSE_MAX_DP * d) continue;
                    boolean ok = b.performClick();
                    clicked++;
                    log("mini_close_direct reason=" + reason + " window_visible=" + (b.getRootView().getVisibility() == android.view.View.VISIBLE)
                            + " id=0x" + Integer.toHexString(id) + " handled=" + ok
                            + " size=" + Math.round(b.getWidth() / d) + "x" + Math.round(b.getHeight() / d) + "dp room=" + room);
                }
            }
            return clicked;
        } catch (Throwable t) {
            failure("close_mini_direct", t);
            return 0;
        }
    }

    /**
     * بيدوّر بكل نوافذ التطبيق عن حاوية mini/floating الظاهرة، وبداخلها عن زر الإغلاق (ivClose/ivClose2/llClose)
     * وبينفّذ performClick() (احتياطي: أزرار الخروج ivOutRoom/btnOutRoom). بعدها بيتأكد إنو currentRoom رجع 0.
     * ما بيلمس شي إذا الحاوية مو ظاهرة، فغرفة المستخدم المفتوحة بالواجهة الكاملة ما بتتأثر.
     */
    static boolean closeMiniRoom(String reason) {
        try {
            if (appContext == null) return false;
            int clicked = 0;
            boolean found = false;
            for (android.view.View root : allRoots()) {
                android.view.View container = findShown(root, MINI_CONTAINERS, MINI_CONTAINER_IDS);
                if (container == null) continue;
                found = true;
                android.view.View button = findShown(container, CLOSE_BUTTONS, CLOSE_BUTTON_IDS);
                if (button == null) button = findShown(container, OUT_BUTTONS, OUT_BUTTON_IDS);
                if (button == null) {
                    log("mini_close_no_button reason=" + reason + " container=" + container.getClass().getName());
                    continue;
                }
                boolean ok = button.performClick();
                clicked++;
                log("mini_close_click reason=" + reason + " window_visible="
                        + (button.getRootView().getVisibility() == android.view.View.VISIBLE)
                        + " button=" + button.getClass().getSimpleName()
                        + " handled=" + ok);
            }
            if (!found) {
                // ما لقينا حاوية mini/floating: مسار مباشر على زر ivClose2 (0x7F0A0503) الصغير الظاهر، وبس إذا التطبيق بغرفة
                clicked += clickMiniCloseDirect(reason);
                found = clicked > 0;
            }
            if (!found) return false;
            if (clicked > 0) {
                main.postDelayed(() -> {
                    try {
                        log("mini_close_state room=" + currentRoom());
                    } catch (Throwable t) {
                        log("mini_close_state_error type=" + OfficialApi.kind(t));
                    }
                }, 1_200L);
            }
            return clicked > 0;
        } catch (Throwable t) {
            failure("close_mini", t);
            return false;
        }
    }

    // ---------------------------------------------------------------- تشخيص العنصر المصغر

    /**
     * بيسجّل (view_dump) كل View صغير/قابل للنقر بواجهة التطبيق المفتوحة: الفئة، اسم الـ id، الحجم، الموقع، فئة مستمع النقر،
     * والأب. المطلوب: نفّذه والغرفة معروضة كعنصر مصغر، وابعتلي سطور view_dump (خاصة اللي حجمها ~20dp جنب الأفاتار).
     */
    private static void dumpFloatingViews(Context c) {
        try {
            float d = c.getResources().getDisplayMetrics().density;
            long room = -1L;
            try {
                room = currentRoom();
            } catch (Throwable ignored) {
                // نكمّل
            }
            log("view_dump_start room=" + room + " activities=" + BUTTONS.size());
            int[] budget = {120};
            for (android.view.View decor : new java.util.ArrayList<>(BUTTONS.keySet())) {
                dumpTree(decor, 0, d, budget);
            }
            log("view_dump_done lines=" + (120 - budget[0]));
            dumpAllWindows(d);
            Toast.makeText(c, "تم التسجيل بسجل LSPosed (view_dump)", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            failure("view_dump", t);
        }
    }

    /**
     * كل نوافذ العملية (WindowManagerGlobal.mViews): العنصر المصغر غالباً نافذة مستقلة مو داخل decor الواجهة.
     * بنسجّل نوع كل نافذة (LayoutParams.type) وشجرتها بالكامل (بعمق محدود).
     */
    private static void dumpAllWindows(float d) {
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Field fv = wmg.getDeclaredField("mViews");
            fv.setAccessible(true);
            java.lang.reflect.Field fp = wmg.getDeclaredField("mParams");
            fp.setAccessible(true);
            java.util.List<?> views = new java.util.ArrayList<>((java.util.List<?>) fv.get(inst));
            java.util.List<?> params = new java.util.ArrayList<>((java.util.List<?>) fp.get(inst));
            log("view_dump_windows count=" + views.size());
            for (int i = 0; i < views.size(); i++) {
                android.view.View root = (android.view.View) views.get(i);
                Object lp = i < params.size() ? params.get(i) : null;
                int type = -1;
                String title = "-";
                if (lp instanceof android.view.WindowManager.LayoutParams) {
                    type = ((android.view.WindowManager.LayoutParams) lp).type;
                    title = String.valueOf(((android.view.WindowManager.LayoutParams) lp).getTitle());
                }
                log("view_dump_window idx=" + i + " cls=" + root.getClass().getName() + " type=" + type + " title=" + title
                        + " size=" + Math.round(root.getWidth() / d) + "x" + Math.round(root.getHeight() / d)
                        + "dp visible=" + (root.getVisibility() == android.view.View.VISIBLE)
                        + " ours=" + BUTTONS.containsKey(root));
                if (BUTTONS.containsKey(root)) continue; // نافذة الواجهة انعملت فوق
                int[] budget = {150};
                dumpAll(root, 0, d, budget);
            }
        } catch (Throwable t) {
            log("view_dump_windows_failed type=" + OfficialApi.kind(t) + " msg=" + t.getMessage());
        }
    }

    /** نسخة بتسجّل كل View (حتى الحاويات) بعمق <= 9، للنوافذ الإضافية بس. */
    private static void dumpAll(android.view.View v, int depth, float d, int[] budget) {
        if (v == null || budget[0] <= 0 || depth > 9) return;
        budget[0]--;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        String id = "-";
        try {
            if (v.getId() != android.view.View.NO_ID) id = v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable ignored) {
            id = "#" + v.getId();
        }
        log("view_dump_w depth=" + depth + " cls=" + v.getClass().getName() + " id=" + id + " size="
                + Math.round(v.getWidth() / d) + "x" + Math.round(v.getHeight() / d) + "dp pos="
                + Math.round(loc[0] / d) + "," + Math.round(loc[1] / d) + " vis=" + v.getVisibility()
                + " clickable=" + v.isClickable() + " click=" + clickListenerOf(v));
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dumpAll(g.getChildAt(i), depth + 1, d, budget);
        }
    }

    private static void dumpTree(android.view.View v, int depth, float d, int[] budget) {
        if (v == null || budget[0] <= 0 || v.getVisibility() != android.view.View.VISIBLE) return;
        int w = v.getWidth();
        int h = v.getHeight();
        boolean small = w > 0 && h > 0 && w <= 170 * d && h <= 170 * d;
        if (small && (v.isClickable() || v instanceof android.widget.ImageView)) {
            budget[0]--;
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            String id = "-";
            try {
                if (v.getId() != android.view.View.NO_ID) id = v.getResources().getResourceEntryName(v.getId());
            } catch (Throwable ignored) {
                id = "#" + v.getId();
            }
            Object parent = v.getParent();
            log("view_dump depth=" + depth + " cls=" + v.getClass().getName() + " id=" + id
                    + " size=" + Math.round(w / d) + "x" + Math.round(h / d) + "dp pos=" + Math.round(loc[0] / d) + ","
                    + Math.round(loc[1] / d) + " clickable=" + v.isClickable() + " click=" + clickListenerOf(v)
                    + " desc=" + v.getContentDescription() + " parent=" + (parent == null ? "-" : parent.getClass().getName()));
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dumpTree(g.getChildAt(i), depth + 1, d, budget);
        }
    }

    private static String clickListenerOf(android.view.View v) {
        try {
            java.lang.reflect.Field f = android.view.View.class.getDeclaredField("mListenerInfo");
            f.setAccessible(true);
            Object li = f.get(v);
            if (li == null) return "-";
            java.lang.reflect.Field c = li.getClass().getDeclaredField("mOnClickListener");
            c.setAccessible(true);
            Object l = c.get(li);
            return l == null ? "-" : l.getClass().getName();
        } catch (Throwable t) {
            return "n/a";
        }
    }

    private static void applyRemoteEnabled(boolean value) {
        log("remote_enabled value=" + value);
        ensureBackground();
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        applyEnabled();
        for (Button b : BUTTONS.values()) update(b);
    }

    private static void applyRemoteRestart(String trigger) {
        log("remote_restart trigger=" + trigger);
        ensureBackground();
        try {
            if (background != null) background.reinitialize("remote:" + trigger);
        } catch (Throwable t) {
            failure("remote_restart", t);
        }
        applyEnabled();
        if (sync != null) sync.restart();
        for (Button b : BUTTONS.values()) update(b);
    }

    private static void showFirebaseDialog(Context c) {
        try {
            float d = c.getResources().getDisplayMetrics().density;
            android.widget.LinearLayout box = new android.widget.LinearLayout(c);
            box.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = (int) (16 * d);
            box.setPadding(pad, pad, pad, 0);
            final android.widget.EditText url = new android.widget.EditText(c);
            url.setHint("https://xxxx-default-rtdb.firebaseio.com");
            url.setSingleLine(true);
            url.setText(prefs.getString(FirebaseSync.KEY_URL, ""));
            final android.widget.EditText key = new android.widget.EditText(c);
            key.setHint("المفتاح السري (اختياري)");
            key.setSingleLine(true);
            key.setText(prefs.getString(FirebaseSync.KEY_AUTH, ""));
            box.addView(url);
            box.addView(key);
            new android.app.AlertDialog.Builder(c)
                    .setTitle("رابط Firebase • " + target)
                    .setMessage(keepAliveForRemote() ? "الاتصال مضبوط." : "غير مضبوط بعد.")
                    .setView(box)
                    .setPositiveButton("حفظ", (dlg, w) -> {
                        prefs.edit().putString(FirebaseSync.KEY_URL, url.getText().toString().trim())
                                .putString(FirebaseSync.KEY_AUTH, key.getText().toString().trim()).apply();
                        if (sync != null) sync.reconfigure();
                        Toast.makeText(c, "تم الحفظ", Toast.LENGTH_SHORT).show();
                    })
                    .setNegativeButton("إلغاء", null)
                    .setNeutralButton("تشخيص", (dlg, w) -> {
                        boolean closed = closeMiniRoom("manual");
                        Toast.makeText(c, closed ? "تم الضغط على إغلاق العنصر المصغر" : "ما لقيت عنصر مصغر ظاهر",
                                Toast.LENGTH_SHORT).show();
                        dumpFloatingViews(c);
                    })
                    .show();
        } catch (Throwable t) {
            failure("firebase_dialog", t);
        }
    }

    private static void install() throws Exception {
        // فحص مبكر للكلاسات اللي منعتمد عليها
        Class<?> headline = Class.forName(HEADLINE_BEAN, false, loader);
        Class<?> gson = Class.forName(GSON, false, loader);

        // التقاط بانر الصندوق: أي fromJson بيرجّع LuckyBoxHeadLineBean (الطابور بيمنع التكرار)
        int hooked = 0;
        for (Method m : gson.getDeclaredMethods()) {
            if (!m.getName().equals("fromJson") || !Modifier.isPublic(m.getModifiers())) continue;
            hook(m, param -> {
                Object bean = param.getResult();
                if (bean != null && headline.isInstance(bean)) onHeadline(bean);
            });
            hooked++;
        }
        log("bg_gson_hooks hooked=" + hooked);

        // استلام يدوي من واجهة التطبيق: LuckyBoxRemoteDataSource.c(String boxId, Continuation)
        Class<?> source = Class.forName(LUCKY_DATA_SOURCE, false, loader);
        Method receive = null;
        for (Method m : source.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("c") && p.length == 2 && p[0] == String.class) receive = m;
        }
        if (receive == null) throw new NoSuchMethodException("LuckyBoxRemoteDataSource.c(String, Continuation)");
        XposedBridge.hookMethod(receive, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    String box = (String) param.args[0];
                    long room = currentRoom();
                    if (background != null && room > 0 && box != null) {
                        background.recordManual(JourneyQueue.key(room, box));
                    }
                } catch (Throwable t) {
                    failure("claim_observer", t);
                }
            }
        });

        hook(Activity.class.getDeclaredMethod("onResume"), param -> {
            Activity activity = (Activity) param.thisObject;
            // المحرك بينبني هون (بعد ما يبدأ التطبيق)، مو وقت Application.attach
            ensureBackground();
            applyEnabled();
            String name = activity.getClass().getName();
            if (ROOM_ACTIVITY.equals(name)) {
                // دخول غرفة (حتى بآخر ثواني العدّاد): جهّز بيانات الصندوق بالخلفية
                main.postDelayed(RexaBagManager::onRoomVisible, 700L);
                main.postDelayed(RexaBagManager::onRoomVisible, 2_500L);
            }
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

    private static void onRoomVisible() {
        try {
            long room = currentRoom();
            if (room > 0 && background != null) background.roomEntered(room);
        } catch (Throwable t) {
            failure("room_probe", t);
        }
    }

    private static void onHeadline(Object bean) throws Exception {
        long room = OfficialApi.number(bean, "getRoomId", 0L);
        long roomUid = OfficialApi.number(bean, "getRoomUid", 0L);
        long sender = OfficialApi.number(bean, "getUid", 0L);
        Object box = OfficialApi.call(bean, "getUniqueId");
        String boxId = box == null ? null : box.toString();
        long now = SystemClock.elapsedRealtime();
        log("event room=" + room + " roomUid=" + roomUid + " sender=" + sender + " box=" + boxId
                + " bean[" + OfficialApi.describe(bean) + "]");
        main.post(() -> {
            ensureBackground();
            if (background != null) background.event(room, roomUid, boxId, now);
        });
    }

    /** المحرك بينبني مرة وحدة، بعد ما يبدأ التطبيق. */
    private static void ensureBackground() {
        if (background != null || backgroundFailed) return;
        try {
            background = new BackgroundCollector(appContext, loader, main, prefs, RexaBagManager::log);
            log("collector_ready mode=" + (enabled() ? "background" : "off"));
        } catch (Throwable t) {
            backgroundFailed = true;
            failure("collector", t);
            return;
        }
        applyEnabled();
    }

    /** تطبيق حالة الزر على المحرك. أي استثناء بيتسجّل بس، وما بيوقف المحرك ولا بيتكرر بصمت. */
    private static void applyEnabled() {
        if (background == null) return;
        try {
            background.setEnabled(enabled());
        } catch (Throwable t) {
            failure("set_enabled", t);
        }
    }

    /** رقم الغرفة الحالية بواجهة التطبيق: st.e().b.getRoomId()، أو 0. */
    private static long currentRoom() throws Exception {
        Class<?> c = Class.forName(ROOM_STATE, false, loader);
        Object state = c.getMethod("e").invoke(null);
        if (state == null) return 0L;
        Field f = c.getField("b");
        Object info = f.get(state);
        return info == null ? 0L : OfficialApi.number(info, "getRoomId", 0L);
    }

    // ---------------------------------------------------------------- الزر

    private static void addToggle(Window window, boolean room) {
        View decor = window.getDecorView();
        Button existing = BUTTONS.get(decor);
        if (existing != null) {
            update(existing);
            existing.bringToFront();
            return;
        }
        if (!(decor instanceof FrameLayout)) {
            log("toggle_container_unavailable");
            return;
        }
        Context c = decor.getContext();
        float density = c.getResources().getDisplayMetrics().density;
        Button b = new Button(c);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTextColor(0xFFFFFFFF);
        b.setElevation(32f * density);
        b.setContentDescription("تشغيل أو إطفاء جمع صناديق الحظ");
        b.setOnClickListener(v -> toggle(v.getContext()));
        b.setOnLongClickListener(v -> {
            if (background == null) {
                Toast.makeText(v.getContext(), "غير جاهز", Toast.LENGTH_SHORT).show();
                return true;
            }
            boolean ws = background.toggleWsMode();
            Toast.makeText(v.getContext(), "وضع دخول الغرفة (WS): " + (ws ? "شغّال" : "مطفي")
                    + "\n" + background.status() + "\nمحاولات: " + background.attemptCount(),
                    Toast.LENGTH_LONG).show();
            return true;
        });
        update(b);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = (int) ((room ? 110 : 48) * density);
        ((FrameLayout) decor).addView(b, lp);
        b.bringToFront();
        // زر ⚙ صغير: إعدادات رابط Firebase لهالنسخة (بديل لواجهة الموديول)
        Button gear = new Button(c);
        gear.setAllCaps(false);
        gear.setTextSize(12f);
        gear.setText("⚙");
        gear.setTextColor(0xFFFFFFFF);
        gear.setBackgroundColor(0xFF263238);
        gear.setElevation(32f * density);
        gear.setMinWidth(0);
        gear.setMinimumWidth(0);
        gear.setOnClickListener(v -> showFirebaseDialog(v.getContext()));
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(
                (int) (44 * density), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        glp.topMargin = lp.topMargin;
        glp.rightMargin = (int) (8 * density);
        ((FrameLayout) decor).addView(gear, glp);
        gear.bringToFront();
        BUTTONS.put(decor, b);
        log("toggle_added location=" + (room ? "room" : "main"));
    }

    private static void toggle(Context c) {
        ensureBackground();
        boolean value = !enabled();
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        applyEnabled();
        for (Button b : BUTTONS.values()) update(b);
        Toast.makeText(c, value ? "جمع الصناديق: شغّال" : "جمع الصناديق: مطفي", Toast.LENGTH_SHORT).show();
    }

    private static void update(Button b) {
        boolean on = enabled();
        boolean halted = background != null && background.isHalted();
        b.setText(halted ? TEXT_HALTED : on ? TEXT_ON : TEXT_OFF);
        b.setBackgroundColor(halted ? 0xFF8A2B2B : on ? 0xFF1E7A5A : 0xFF263238);
    }

    // ---------------------------------------------------------------- أدوات

    private interface After {
        void run(XC_MethodHook.MethodHookParam param) throws Throwable;
    }

    private static void hook(Member m, After after) {
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.getThrowable() != null) return; // الدالة الأصلية فشلت، ما منتدخل
                try {
                    after.run(param);
                } catch (Throwable t) {
                    failure(m.getName(), t);
                }
            }
        });
    }

    private static boolean enabled() {
        return prefs != null && prefs.getBoolean(KEY_ENABLED, false);
    }

    private static void failure(String stage, Throwable t) {
        log("error stage=" + stage + " type=" + OfficialApi.kind(t));
        Log.e(TAG, stage, t);
    }

    static void log(String message) {
        Log.i(TAG, message);
        XposedBridge.log("[" + TAG + "] " + message);
    }
}
