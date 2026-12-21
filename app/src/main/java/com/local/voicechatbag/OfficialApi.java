package com.local.voicechatbag;

final class OfficialApi {
    static long number(Object target, String name, long fallback) {
        return fallback;
    }
    static String kind(Throwable t) {
        return t.getClass().getSimpleName();
    }
}
