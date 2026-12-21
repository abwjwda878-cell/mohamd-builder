package com.local.rexabag;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;

import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * بيستعير خدمة الغرفة تبع ريكسا (NotificationService، نوعها mediaPlayback|microphone = 0x82) حتى يضل
 * التطبيق عايش بالخلفية، مع إشعار ثابت وWakeLock.
 *
 * NotificationService بالـ dex بتعمل override لـ onStartCommand، فبنعمل hook على دالتها مباشرة. وما بتعمل
 * override لـ onDestroy، فبنعمل hook على android.app.Service.onDestroy وبنفلتر باسم الكلاس.
 *
 * إذا الأندرويد رفض يشغّل الخدمة (مثلاً بدون صلاحية التسجيل) بنتراجع لوضع WakeLock فقط، والمحرك
 * بيضل شغّال ما دام العملية عايشة.
 */
final class BackgroundHost {

    static final String ACTION = "com.local.rexabag.BACKGROUND";
    static final String SERVICE = "com.rif.star.room.service.NotificationService";
    private static final String CHANNEL = "rexa_bag_local";
    private static final String RESULTS_CHANNEL = "rexa_bag_results";
    private static final int RESULTS_ID_BASE = 0x13000;
    private static final int NOTIFICATION_ID = 0x12001;
    private static final long LOCK_MS = 10 * 60_000L;
    private static final long RENEW_MS = 5 * 60_000L;
    private static final long RESTART_MS = 3_000L;
    private static final long OP_LOCK_MAX_MS = 15 * 60_000L;
    private static final long OP_LOCK_SLACK_MS = 60_000L;

    private final Context context;
    private final Handler main;
    private final BooleanSupplier inRoom;
    private final Consumer<String> log;
    private final Runnable refresh = this::renewLock;
    private final Runnable restart = () -> {
        if (this.wanted && this.service == null && !this.degraded) setWanted(true);
    };

    private PowerManager.WakeLock lock;
    /** ريكسا ما عنده صلاحية WAKE_LOCK بالـ Manifest: بنكمّل بدونه (الخدمة الأمامية بتبقي العملية عايشة). */
    private boolean lockDenied;
    /** WakeLock مؤقت لنافذة الاستلام: من bg_deadline_armed لحد bg_terminal. */
    private PowerManager.WakeLock opLock;
    private boolean opLockDenied;
    private Service service;
    private boolean wanted;
    private boolean owned;
    /** الخدمة ما اشتغلت: منكمّل بـ WakeLock فقط. */
    private boolean degraded;

    BackgroundHost(Context context, ClassLoader cl, Handler main, BooleanSupplier inRoom, Consumer<String> log)
            throws Exception {
        this.context = context;
        this.main = main;
        this.inRoom = inRoom;
        this.log = log;

        // التأكد إنو الكلاس موجود بالتطبيق، بعدين hook عام على Service مع فلتر الاسم
        Class<?> serviceClass = Class.forName(SERVICE, false, cl);
        Method start = declared(serviceClass, "onStartCommand", Intent.class, int.class, int.class);
        XposedBridge.hookMethod(start, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (isHost(param.thisObject)) onStart(param);
            }
        });
        Method destroy = declared(serviceClass, "onDestroy");
        XposedBridge.hookMethod(destroy, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!isHost(param.thisObject) || service == null || service != param.thisObject) return;
                service = null;
                owned = false;
                releaseLock();
                log.accept("bg_host_destroyed");
                if (wanted && !degraded) {
                    main.removeCallbacks(restart);
                    main.postDelayed(restart, RESTART_MS);
                }
            }
        });
        log.accept("bg_host_hooks service=" + SERVICE);
    }

    /** دالة الخدمة نفسها إذا عاملة override، وإلا دالة android.app.Service (والفلتر بالاسم). */
    private static Method declared(Class<?> serviceClass, String name, Class<?>... types) throws Exception {
        try {
            return serviceClass.getDeclaredMethod(name, types);
        } catch (NoSuchMethodException e) {
            return Service.class.getDeclaredMethod(name, types);
        }
    }

    private static boolean isHost(Object o) {
        return o != null && SERVICE.equals(o.getClass().getName());
    }

    private void onStart(XC_MethodHook.MethodHookParam param) {
        Intent intent = (Intent) param.args[0];
        String action = intent == null ? null : intent.getAction();
        boolean ours = ACTION.equals(action);
        boolean takeover = owned && wanted && action == null; // أندرويد أعاد تشغيلها بعد قتلها
        if (!ours && !takeover) return; // التطبيق عم يستخدم خدمته طبيعي (داخل غرفة)

        Service self = (Service) param.thisObject;
        try {
            if (!wanted) {
                // انطلب التشغيل وبعدين انطفت الميزة: لازم startForeground قبل الإيقاف
                notification(self);
                self.stopSelf();
                param.setResult(Service.START_NOT_STICKY);
                log.accept("bg_host_start_cancelled");
                return;
            }
            service = self;
            owned = true;
            notification(self);
            renewLock();
            param.setResult(Service.START_STICKY);
            log.accept("bg_host_ready foreground=true wakelock=" + !lockDenied);
        } catch (Throwable t) {
            log.accept("bg_host_error type=" + OfficialApi.kind(t));
            if (ours) {
                try {
                    self.stopSelf();
                } catch (Throwable ignored) {
                    // ما في شي نعمله
                }
                service = null;
                owned = false;
                param.setResult(Service.START_NOT_STICKY);
                degrade("start_foreground_failed");
            }
        }
    }

    void setWanted(boolean value) {
        wanted = value;
        if (value) {
            if (service != null) return;
            if (degraded) {
                renewLock();
                return;
            }
            // الخدمة معلنة بنوعين (mediaPlayback|microphone). منشغّلها بـ mediaPlayback بس (متل ما بيعمل التطبيق
            // لما ما في صلاحية ميكروفون)، فما منحتاج RECORD_AUDIO.
            try {
                Intent intent = new Intent().setClassName(context, SERVICE).setAction(ACTION);
                context.startForegroundService(intent);
            } catch (Throwable t) {
                log.accept("bg_host_start_failed type=" + OfficialApi.kind(t));
                degrade("start_service_failed");
            }
            return;
        }
        main.removeCallbacks(restart);
        releaseLock();
        if (service != null && owned) {
            try {
                if (!inRoom.getAsBoolean()) service.stopSelf(); // داخل غرفة؟ الخدمة للتطبيق
            } catch (Throwable t) {
                log.accept("bg_host_stop_failed type=" + OfficialApi.kind(t));
            }
        }
    }

    /**
     * PARTIAL_WAKE_LOCK مؤقت لنافذة الاستلام. بيتجدّد (acquire بمهلة) كل ما انستدعى، ومهلته محدودة كأمان حتى ما
     * يضل مشدود إذا صار خلل. بيتحرر صراحةً بـ releaseOperation() عند bg_terminal.
     * إذا التطبيق (أو النسخة المستنسخة) ما عنده صلاحية WAKE_LOCK بيتسجّل bg_op_wakelock_unavailable،
     * وبيشتغل بدالو منبّه AlarmManager الدقيق بـ ReadyAlarm.
     */
    void holdForOperation(long expectedMs) {
        if (opLockDenied) return;
        try {
            if (opLock == null) {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                opLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.getPackageName() + ":ClaimWindow");
                opLock.setReferenceCounted(false);
            }
            boolean fresh = !opLock.isHeld();
            opLock.acquire(Math.max(30_000L, Math.min(OP_LOCK_MAX_MS, Math.max(0L, expectedMs) + OP_LOCK_SLACK_MS)));
            if (fresh) log.accept("bg_op_wakelock acquired");
        } catch (SecurityException e) {
            opLockDenied = true;
            log.accept("bg_op_wakelock_unavailable reason=no_wake_lock_permission (using exact alarm fallback)");
        } catch (Throwable t) {
            log.accept("bg_op_wakelock_error type=" + OfficialApi.kind(t));
        }
    }

    boolean operationLockHeld() {
        return opLockDenied || (opLock != null && opLock.isHeld());
    }

    void releaseOperation() {
        try {
            if (opLock != null && opLock.isHeld()) {
                opLock.release();
                log.accept("bg_op_wakelock released");
            }
        } catch (Throwable t) {
            log.accept("bg_op_wakelock_error type=" + OfficialApi.kind(t));
        }
    }

    /**
     * إعادة تشغيل الخدمة الأمامية (إعادة التنشيط عن بُعد): بيحرر الأقفال، وبيوقف خدمتنا (إذا مو داخل غرفة)
     * وهوك onDestroy بيعيد تشغيلها خلال RESTART_MS. إذا ما في خدمة قائمة بيشغّلها مباشرة.
     */
    void restartService() {
        if (!wanted) return;
        main.removeCallbacks(restart);
        releaseLock();
        releaseOperation();
        degraded = false;
        Service s = service;
        boolean busy;
        try {
            busy = inRoom.getAsBoolean();
        } catch (Throwable t) {
            busy = true;
        }
        if (s != null && owned && !busy) {
            try {
                s.stopSelf();
                log.accept("bg_host_restart requested");
                return;
            } catch (Throwable t) {
                log.accept("bg_host_restart_failed type=" + OfficialApi.kind(t));
            }
        }
        if (s == null) setWanted(true);
        else renewLock();
    }

    boolean ready() {
        return wanted && (service != null || degraded) && (lockDenied || (lock != null && lock.isHeld()));
    }

    private void degrade(String reason) {
        if (degraded) return;
        degraded = true;
        log.accept("bg_host_degraded reason=" + reason + " mode=wakelock_only");
        if (wanted) renewLock();
    }

    private static final String DEFAULT_TEXT = "مراقبة الحقائب والدخول والمطالبة على هاتفك فقط";
    private String notificationText = DEFAULT_TEXT;

    /** إعادة تنشيط بعد صمت طويل (Watchdog): بيتأكد إنو الخدمة الأمامية والـ WakeLock شغّالين، وبيحدّث نص الإشعار الثابت. */
    void reactivate(String reason, long idleMs) {
        if (!wanted) return;
        log.accept("bg_host_reactivate reason=" + reason + " idle_ms=" + idleMs);
        if (service == null && !degraded) {
            main.removeCallbacks(restart);
            setWanted(true);
        } else {
            renewLock();
        }
        refreshNotification("آخر نشاط قبل " + Math.max(1L, idleMs / 60_000L) + " د • أُعيد التنشيط "
                + new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()));
    }

    /** تحديث نص الإشعار الثابت (نفس الـ id، فبيحدّث إشعار الخدمة الأمامية). */
    void refreshNotification(String text) {
        notificationText = text == null ? DEFAULT_TEXT : text;
        if (service == null) return;
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIFICATION_ID, buildNotification());
        } catch (Throwable t) {
            log.accept("bg_notification_refresh_error type=" + OfficialApi.kind(t));
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Rexa local collector",
                NotificationManager.IMPORTANCE_LOW));
        Notification.Builder b = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("REXA • الجمع بالخلفية مفعّل")
                .setContentText(notificationText)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (launch != null) {
            b.setContentIntent(PendingIntent.getActivity(context, 0xA8D, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        return b.build();
    }

    private void notification(Service target) {
        Notification n = buildNotification();
        // الخدمة معلنة بنوعين (mediaPlayback و microphone). منشغّلها بنوع mediaPlayback بس، فما منحتاج صلاحية التسجيل.
        if (Build.VERSION.SDK_INT >= 29) {
            target.startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            target.startForeground(NOTIFICATION_ID, n);
        }
    }

    /** إشعار محلي لنتيجة الجمع. */
    void notice(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(RESULTS_CHANNEL, "نتائج جمع الحقائب",
                    NotificationManager.IMPORTANCE_DEFAULT));
            Notification n = new Notification.Builder(context, RESULTS_CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .build();
            nm.notify(RESULTS_ID_BASE + (int) (System.currentTimeMillis() % 1000), n);
        } catch (Throwable t) {
            log.accept("notice_error type=" + OfficialApi.kind(t));
        }
    }

    private void renewLock() {
        if (!wanted || (service == null && !degraded)) return;
        if (lockDenied) return;
        try {
            if (lock == null) {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.getPackageName() + ":LocalBagCollector");
                lock.setReferenceCounted(false);
            }
            lock.acquire(LOCK_MS);
        } catch (SecurityException e) {
            // التطبيق ما عنده WAKE_LOCK: ما بيوقف المحرك، بس الجهاز ممكن ينام نوم عميق والمنبّه يتأخر
            lockDenied = true;
            log.accept("bg_wakelock_unavailable reason=no_wake_lock_permission (continuing without it)");
            return;
        }
        main.removeCallbacks(refresh);
        main.postDelayed(refresh, RENEW_MS);
    }

    private void releaseLock() {
        main.removeCallbacks(refresh);
        if (lock != null && lock.isHeld()) lock.release();
    }
}
