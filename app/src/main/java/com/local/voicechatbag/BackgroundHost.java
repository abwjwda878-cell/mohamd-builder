package com.local.voicechatbag;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.PowerManager;

import java.lang.reflect.Method;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

final class BackgroundHost {

    static final String ACTION = "com.local.voicechatbag.BACKGROUND";
    static final String SERVICE = "com.audio.ui.audioroom.notify.BackToRoomNotifyForegroundService";
    private static final String CHANNEL = "voicechat_bag_local";
    private static final int NOTIFICATION_ID = 0x12001;

    private final Context context;
    private final Handler main;
    private final BooleanSupplier inRoom;
    private final Consumer<String> log;
    
    private PowerManager.WakeLock lock;
    private Service service;
    private boolean wanted;
    private boolean owned;

    BackgroundHost(Context context, ClassLoader cl, Handler main, BooleanSupplier inRoom, Consumer<String> log)
            throws Exception {
        this.context = context;
        this.main = main;
        this.inRoom = inRoom;
        this.log = log;

        Class<?> serviceClass = Class.forName(SERVICE, false, cl);
        Method start = serviceClass.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class);
        XposedBridge.hookMethod(start, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (SERVICE.equals(param.thisObject.getClass().getName())) {
                    service = (Service) param.thisObject;
                    owned = true;
                    notification(service);
                }
            }
        });
    }

    void setWanted(boolean value) {
        wanted = value;
        if (value) {
            try {
                Intent intent = new Intent().setClassName(context, SERVICE).setAction(ACTION);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent);
                } else {
                    context.startForegroundService(intent);
                }
            } catch (Throwable t) {
                log.accept("host_start_failed: " + t.getMessage());
            }
        }
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "VoiceChat local collector",
                NotificationManager.IMPORTANCE_LOW));
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("VoiceChat • الجمع بالخلفية مفعّل")
                .setContentText("مراقبة الصناديق على هاتفك فقط")
                .setOngoing(true)
                .build();
    }

    private void notification(Service target) {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            target.startForeground(NOTIFICATION_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            target.startForeground(NOTIFICATION_ID, n);
        }
    }
}
