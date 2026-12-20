package com.local.rexabag;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;

/**
 * منبّه واحد بيشتغل لحظة جاهزية الكيس.
 *
 * الـ Handler بيعتمد على uptime، وهاد بيوقف لما الجهاز ينام نوم عميق، والموعد بيعتمد
 * على elapsedRealtime. فلما يصحى المنبّه بيرجع يحسب الوقت الباقي، وإذا لسا بكّير
 * بيرجع يجدول حاله. والـ generation بيضمن إنو منبّه ملغى ما يشتغل أبداً.
 *
 * بالإضافة للـ Handler منسجّل منبّه AlarmManager.setExactAndAllowWhileIdle من نوع ELAPSED_REALTIME_WAKEUP
 * (بيشتغل حتى بوضع Doze). إذا صلاحية SCHEDULE_EXACT_ALARM مو متوفرة بنرجع لـ setAndAllowWhileIdle.
 * الاثنين بيشغّلوا نفس الـ Runnable والـ token بيمنع التنفيذ المزدوج.
 * (الـ PARTIAL_WAKE_LOCK المؤقت بيمسكه BackgroundHost.holdForOperation طوال العدّ التنازلي.)
 */
final class ReadyAlarm {

    /** ما منستعمل AlarmManager للمواعيد القريبة (الـ Handler كافي ومعو WakeLock). */
    private static final long MIN_ALARM_MS = 600L;

    private final Handler main;
    private final AlarmManager alarms;
    private final Context context;
    private final String action;
    private PendingIntent alarmIntent;
    private boolean receiverRegistered;
    private long generation;
    private Runnable pending;
    private Runnable alarmTarget;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            Runnable r = alarmTarget;
            if (r != null) r.run(); // بيشتغل على الـ main handler
        }
    };

    ReadyAlarm(Handler main, Context context) {
        this.main = main;
        this.context = context;
        this.action = context.getPackageName() + ".REXA_BAG_READY";
        AlarmManager am = null;
        try {
            am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        } catch (Throwable ignored) {
            // بدون منبّه النظام: منكمّل بالـ Handler
        }
        this.alarms = am;
    }

    /** @param target وقت بصيغة SystemClock.elapsedRealtime() */
    void arm(long target, Runnable action) {
        cancel();
        final long token = generation;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (token != generation || pending != this) return;
                long remaining = Math.max(0L, target - SystemClock.elapsedRealtime());
                if (remaining > 0) {
                    main.postAtTime(this, SystemClock.uptimeMillis() + remaining);
                    return;
                }
                pending = null;
                clearAlarm();
                action.run();
            }
        };
        pending = r;
        main.postAtTime(r, SystemClock.uptimeMillis()
                + Math.max(0L, target - SystemClock.elapsedRealtime()));
        scheduleWake(target, r);
    }

    void cancel() {
        generation++;
        if (pending != null) main.removeCallbacks(pending);
        pending = null;
        clearAlarm();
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

    private void scheduleWake(long target, Runnable r) {
        if (alarms == null || target - SystemClock.elapsedRealtime() < MIN_ALARM_MS) return;
        if (!ensureReceiver()) return;
        try {
            Intent intent = new Intent(action).setPackage(context.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(context, 0, intent, flags);
            alarmTarget = r;
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pi);
            } catch (Throwable exactDenied) {
                // SCHEDULE_EXACT_ALARM مو ممنوحة: منبّه Doze-safe تقريبي
                alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, target, pi);
            }
            alarmIntent = pi;
        } catch (Throwable ignored) {
            alarmIntent = null;
            alarmTarget = null;
        }
    }

    private void clearAlarm() {
        PendingIntent pi = alarmIntent;
        alarmIntent = null;
        alarmTarget = null;
        if (pi == null || alarms == null) return;
        try {
            alarms.cancel(pi);
            pi.cancel();
        } catch (Throwable ignored) {
            // ما في شي نعمله
        }
    }
}
