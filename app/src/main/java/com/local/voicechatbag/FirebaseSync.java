package com.local.voicechatbag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import java.util.function.Consumer;

final class FirebaseSync {
    static final String KEY_URL = "fb_url";
    static final String KEY_AUTH = "fb_auth";
    private final Consumer<String> log;
    private final Listener listener;
    
    interface Listener {
        void onEnabled(boolean enabled);
        void onRestart(String trigger);
        void onPingOffset(long ms);
        void onCloseMini(boolean enabled);
        void onAutoRestart(boolean enabled);
    }

    interface StateProvider {
        boolean enabled();
        String stage();
        long cooldownUntil();
    }

    FirebaseSync(Context context, SharedPreferences prefs, String pkg, Consumer<String> log, Handler main,
                 Listener listener, StateProvider state) {
        this.log = log;
        this.listener = listener;
    }

    boolean configured() { return false; }
    void start() {}
    void restart() {}
    void reconfigure() {}
    void kick() {}
    void reportResult(long room, String box, long gold, int status) {}
    void reportLoss(long room, String box, int status) {}
    void sendStatusNow() {}
}
