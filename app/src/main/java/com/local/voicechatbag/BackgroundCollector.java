package com.local.voicechatbag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;

import java.util.function.Consumer;

final class BackgroundCollector {
    private final Handler main;
    private final SharedPreferences prefs;
    private final Consumer<String> log;
    private boolean enabled;

    BackgroundCollector(Context context, ClassLoader cl, Handler main, SharedPreferences prefs,
                        Consumer<String> log) throws Exception {
        this.main = main;
        this.prefs = prefs;
        this.log = log;
        log.accept("collector_initialized");
    }

    void setEnabled(boolean value) {
        enabled = value;
        log.accept("collector_enabled=" + value);
    }

    boolean isEnabled() {
        return enabled;
    }

    boolean isHalted() {
        return false;
    }

    String status() {
        return enabled ? "عم يراقب" : "مطفي";
    }

    void reinitialize(String reason) {
        log.accept("reinit reason=" + reason);
    }
}
