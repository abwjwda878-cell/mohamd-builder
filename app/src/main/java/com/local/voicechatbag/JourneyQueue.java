package com.local.voicechatbag;

final class JourneyQueue {
    static String key(long room, String box) {
        return room + ":" + box;
    }
}
