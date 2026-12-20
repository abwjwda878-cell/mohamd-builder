package com.local.rexabag;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;

import java.util.function.Consumer;

/**
 * مراقب دوري كل 90 ثانية: AlarmManager.setExactAndAllowWhileIdle (ELAPSED_REALTIME_WAKEUP) مع PARTIAL_WAKE_LOCK
 * قصير (ثانية وحدة) أثناء الفحص، حتى ما يجمّد MIUI/Doze العملية بصمت.
 *
 * - بدون صلاحية المنبّه الدقيق (SCHEDULE_EXACT_ALARM) بنرجع لـ setAndAllowWhileIdle.
 * - بدون صلاحية WAKE_LOCK بنكمّل بدونه.
 * - Handler احتياطي بنفس الدورة (بيشتغل لو المنبّه ما اشتغل)، والتكرار بيتمنع بفاصل أدنى.
 */
final class Watchdog {

    static final long PERIOD_MS = 90_000L;
    private static final long LOCK_MS = 1_000L;
    private static final long BACKUP_SLACK_MS = 5_000L;

    private final Context context;
    private final Handler main;
    private final Consumer<String> log;
    private final Runnable onTick;
    private final AlarmManager alarms;
    private final String action;
    private final Runnable backup = this::fire;

    private PowerManager.WakeLock lock;
    private boolean lockDenied;
    private PendingIntent alarmIntent;
    private boolean receiverRegistered;
    private boolean running;
    private long lastFireAt;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            fire();
        }
    };

    Watchdog(Context context, Handler main, Consumer<String> log, Runnable onTick) {
        this.context = context;
        this.main = main;
        this.log = log;
        this.onTick = onTick;
        this.action = context.getPackageName() + ".REXA_BAG_WATCHDOG";
        AlarmManager am = null;
        try {
            am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        } catch (Throwable ignored) {
            // بدون منبّه النظام: الـ Handler الاحتياطي فقط
        }
        this.alarms = am;
    }

    void start() {
        if (running) return;
        running = true;
        lastFireAt = SystemClock.elapsedRealtime();
        log.accept("bg_watchdog_started period_ms=" + PERIOD_MS);
        arm();
    }

    void stop() {
        if (!running) return;
        running = false;
        main.removeCallbacks(backup);
        clearAlarm();
        log.accept("bg_watchdog_stopped");
    }

    private void fire() {
        if (!running) return;
        long now = SystemClock.elapsedRealtime();
        // المنبّه والـ Handler الاحتياطي ممكن يشتغلوا مع بعض: فاصل أدنى بينهم
        if (now - lastFireAt < PERIOD_MS / 2) return;
        lastFireAt = now;
        acquireShortLock();
        try {
            onTick.run();
        } catch (Throwable t) {
            log.accept("bg_watchdog_error type=" + OfficialApi.kind(t));
        } finally {
            arm();
        }
    }

    private void acquireShortLock() {
        if (lockDenied) return;
        try {
            if (lock == null) {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, context.getPackageName() + ":Watchdog");
                lock.setReferenceCounted(false);
            }
            lock.acquire(LOCK_MS); // بيتحرر تلقائياً بعد ثانية
        } catch (SecurityException e) {
            lockDenied = true;
            log.accept("bg_watchdog_wakelock_unavailable reason=no_wake_lock_permission");
        } catch (Throwable t) {
            log.accept("bg_watchdog_wakelock_error type=" + OfficialApi.kind(t));
        }
    }

    private void arm() {
        if (!running) return;
        main.removeCallbacks(backup);
        main.postDelayed(backup, PERIOD_MS + BACKUP_SLACK_MS);
        if (alarms == null || !ensureReceiver()) return;
        try {
            Intent intent = new Intent(action).setPackage(context.getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(context, 1, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            long at = SystemClock.elapsedRealtime() + PERIOD_MS;
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            } catch (Throwable exactDenied) {
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            }
            alarmIntent = pi;
        } catch (Throwable t) {
            alarmIntent = null;
        }
    }

    private boolean ensureReceiver() {
        if (receiverRegistered) return true;
        try {
            IntentFilter filter = new IntentFilter(action);
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, null, main, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter, null, main);
            }
            receiverRegistered = true;
        } catch (Throwable t) {
            receiverRegistered = false;
        }
        return receiverRegistered;
    }

    private void clearAlarm() {
        PendingIntent pi = alarmIntent;
        alarmIntent = null;
        if (pi == null || alarms == null) return;
        try {
            alarms.cancel(pi);
            pi.cancel();
        } catch (Throwable ignored) {
            // ما في شي نعمله
        }
    }
}
