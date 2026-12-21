package com.local.voicechatbag;

import android.content.Context;
import android.os.Handler;
import java.util.function.Consumer;

final class Watchdog {
    Watchdog(Context context, Handler main, Consumer<String> log, Runnable onTick) {}
    void start() {}
    void stop() {}
}
