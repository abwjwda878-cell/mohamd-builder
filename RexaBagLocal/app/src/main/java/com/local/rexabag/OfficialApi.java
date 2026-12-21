package com.local.rexabag;

import android.os.Handler;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * يستدعي دوال تطبيق ريكسا (com.rifstar.app 3.9.0) عبر Reflection. النتيجة بترجع دايماً على الـ main thread.
 *
 * متأكَّد من الـ dex:
 *  - حالة الصندوق والعدّاد:  GET activity/queryRoomAll?roomId=..  (og.B(Map) بترجع ApiObservable)
 *      الرد ApiServiceResult<RoomAllDoingsBean>، و RoomAllDoingsBean.giftLuckyBoxVO = LuckyBoxBean.
 *  - الاستلام:  POST gift/luckyBox/receive  (om3.d(uid, roomUid, roomId, boxId, Continuation)) بتوقيع VERIFY_SIGN_V1
 *      اللي بيضيفه التطبيق لحاله. الرد ApiServiceResult<LuckyBoxReceiveBean>.
 *  - دخول/خروج الغرفة (اختياري): WebSocket مشفّر. enterChatRoom / exitChatRoom بنفس طلبات التطبيق، والرد
 *      بيرجع على callback من نوع ux3 (منعترضه بـ hook حتى ما يطلع Toast أو يتغيّر شي بواجهة التطبيق).
 *
 * الأسماء الحقيقية ما بتتشفّر (RetrofitClientManager, ApiObservable, retrofit2.*, kotlin.*)، أما og/om3/mj/st/y33/cr2/pj/xd6/
 * ae6/ux3/es6/on0/lh فمشفّرة لـ 3.9.0 بس: بعد كل تحديث طابقها من جديد بـ jadx.
 */
final class OfficialApi {

    interface Callback {
        void done(Result result);
    }

    static final class Result {
        final boolean success;
        final int code;
        final Object data;
        final String error;

        Result(boolean success, int code, Object data, String error) {
            this.success = success;
            this.code = code;
            this.data = data;
            this.error = error;
        }
    }

    /** الصندوق الحالي بالغرفة (LuckyBoxBean). */
    static final class BoxInfo {
        final String boxId;
        final int countdown;
        final long receiveStartTime;
        final long receiveEndTime;
        final boolean over;
        final boolean status;
        final int receiveStatus;
        /** من luckyBoxInfo (LuckyBoxInfoBean): ممكن يكونوا 0 إذا ما إجوا. */
        final long roomUid;
        final long roomId;
        /** boxId من luckyBoxInfo إذا مختلف عن uniqueId (بنجرّبه بإعادة المحاولة). */
        final String altId;
        /** ساعة السيرفر (ms) إذا وردت بحزمة البيانات، وإلا 0. بتنحسب منها المدة لوقت الفتح بدون تأثير ساعة الهاتف. */
        final long serverTime;

        BoxInfo(String boxId, int countdown, long receiveStartTime, long receiveEndTime, boolean over,
                boolean status, int receiveStatus) {
            this(boxId, countdown, receiveStartTime, receiveEndTime, over, status, receiveStatus, 0L, 0L, null);
        }

        BoxInfo(String boxId, int countdown, long receiveStartTime, long receiveEndTime, boolean over,
                boolean status, int receiveStatus, long roomUid, long roomId, String altId) {
            this(boxId, countdown, receiveStartTime, receiveEndTime, over, status, receiveStatus, roomUid, roomId,
                    altId, 0L);
        }

        BoxInfo(String boxId, int countdown, long receiveStartTime, long receiveEndTime, boolean over,
                boolean status, int receiveStatus, long roomUid, long roomId, String altId, long serverTime) {
            this.serverTime = serverTime;
            this.roomUid = roomUid;
            this.roomId = roomId;
            this.altId = altId;
            this.boxId = boxId;
            this.countdown = countdown;
            this.receiveStartTime = receiveStartTime;
            this.receiveEndTime = receiveEndTime;
            this.over = over;
            this.status = status;
            this.receiveStatus = receiveStatus;
        }

        @Override
        public String toString() {
            return "box=" + boxId + " countdown=" + countdown + " receiveStart=" + receiveStartTime
                    + " receiveEnd=" + receiveEndTime + " over=" + over + " status=" + status
                    + " receiveStatus=" + receiveStatus + " roomUid=" + roomUid + " roomId=" + roomId
                    + " altId=" + altId + " serverTime=" + serverTime;
        }
    }

    static final long TIMEOUT_MS = 30_000L;
    static final long WS_TIMEOUT_MS = 15_000L;
    static final int CODE_TIMEOUT = -2;
    /** قيمة enterType لما المستخدم بيدخل الغرفة بنفسه (BaseRoomFragment.c0). */
    static final int WS_ENTER_TYPE = 12000;

    // أسماء حقيقية
    private static final String CLIENT = "com.rif.star.api.RetrofitClientManager";
    private static final String OBSERVABLE = "com.rif.star.api.call.ApiObservable";
    private static final String RETROFIT_CALLBACK = "retrofit2.Callback";
    private static final String CONTINUATION = "kotlin.coroutines.Continuation";
    private static final String EMPTY_CONTEXT = "kotlin.coroutines.EmptyCoroutineContext";
    // أسماء مشفّرة لـ ريكسا 3.9.0 فقط
    private static final String ROOM_API = "og";     // B(Map) = GET activity/queryRoomAll
    private static final String LUCKY_API = "om3";   // d(uid, roomUid, roomId, boxId, cont) = POST gift/luckyBox/receive
    private static final String USER = "mj";         // static P() -> f() = uid
    private static final String ROOM_STATE = "st";   // static e() -> الحقل العام b = RoomInfo الحالي (أو null)
    private static final String WS_REQUEST = "y33";  // JSONObject
    private static final String WS_ENVELOPE = "cr2"; // r(y33, route)
    private static final String WS_POOL = "pj";      // static t() = xd6
    private static final String WS_CLIENT = "xd6";   // b(y33, ae6)
    private static final String WS_CALLBACK_BASE = "ae6";
    private static final String WS_CALLBACK = "ux3"; // callback جاهز بباني فاضي
    private static final String WS_VERSION = "lh";   // الحقل الثابت i = appVersion

    private final ClassLoader cl;
    private final Handler main;
    private final Method getClient;
    private final Method buildService;
    private final Class<?> roomApi;
    private final Method queryRoomAll;
    private final Class<?> luckyApi;
    private final Method receive;
    private final Method executeApi;
    private final Class<?> retrofitCallback;
    private final Class<?> continuation;
    private final Method getUser;
    private final Method getRoomState;
    private final Class<?> roomStateClass;
    private final Map<Class<?>, Object> services = new HashMap<>();

    // WebSocket (اختياري، بيتجهّز عند أول استخدام)
    private boolean wsReady;
    private String wsError = "";
    private Constructor<?> wsRequestCtor;
    private Constructor<?> wsEnvelopeCtor;
    private Method wsEnvelopeRoute;
    private Method wsPool;
    private Method wsSend;
    private Constructor<?> wsCallbackCtor;
    private Field wsVersion;
    private final Map<Object, WsCall> wsCalls = Collections.synchronizedMap(new IdentityHashMap<>());

    private static final class WsCall {
        final AtomicBoolean done;
        final Callback cb;

        WsCall(AtomicBoolean done, Callback cb) {
            this.done = done;
            this.cb = cb;
        }
    }

    OfficialApi(ClassLoader cl, Handler main) throws Exception {
        this.cl = cl;
        this.main = main;
        Class<?> client = cls(CLIENT);
        getClient = client.getMethod("getInstance");
        buildService = client.getMethod("buildService", Class.class);
        continuation = cls(CONTINUATION);
        roomApi = cls(ROOM_API);
        queryRoomAll = roomApi.getMethod("B", Map.class);
        luckyApi = cls(LUCKY_API);
        receive = luckyApi.getMethod("d", String.class, String.class, String.class, String.class, continuation);
        retrofitCallback = cls(RETROFIT_CALLBACK);
        executeApi = cls(OBSERVABLE).getMethod("executeApi", retrofitCallback);
        Class<?> user = cls(USER);
        getUser = user.getMethod("P");
        roomStateClass = cls(ROOM_STATE);
        getRoomState = roomStateClass.getMethod("e");
        roomStateClass.getField("b");
    }

    // ---------------------------------------------------------------- العمليات

    /** فحص ذاتي بدون أي طلب للشبكة: بنبني خدمتي Retrofit (og و om3) ونقرا uid. */
    Result verify() {
        try {
            if (service(roomApi) == null || service(luckyApi) == null) {
                return new Result(false, -1, null, "service_null");
            }
            return new Result(true, 0, "uid=" + myUid() + " room=" + currentRoom(), "");
        } catch (Throwable t) {
            return failure(t);
        }
    }

    /** حالة الصندوق الحالي بالغرفة (data = BoxInfo، أو null إذا ما في صندوق). */
    void fetchBox(long roomId, Callback cb) {
        final AtomicBoolean done = new AtomicBoolean();
        try {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("roomId", Long.toString(roomId));
            Object observable = queryRoomAll.invoke(service(roomApi), query);
            Object callback = Proxy.newProxyInstance(cl, new Class<?>[]{retrofitCallback}, (proxy, m, a) -> {
                if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, a);
                if ("onResponse".equals(m.getName()) && a != null && a.length > 1) {
                    deliver(done, cb, parseBox(a[1]));
                } else if ("onFailure".equals(m.getName()) && a != null && a.length > 1) {
                    finish(done, cb, failure(a[1] instanceof Throwable ? (Throwable) a[1]
                            : new IllegalStateException("onFailure")));
                }
                return null;
            });
            armTimeout(done, cb, TIMEOUT_MS);
            executeApi.invoke(observable, callback);
        } catch (Throwable t) {
            finish(done, cb, failure(t));
        }
    }

    /** استلام الصندوق: POST gift/luckyBox/receive. */
    void claim(long roomUid, long roomId, String boxId, Callback cb) {
        final AtomicBoolean done = new AtomicBoolean();
        try {
            Object[] args = {Long.toString(myUid()), Long.toString(roomUid), Long.toString(roomId), boxId};
            Object cont = Proxy.newProxyInstance(cl, new Class<?>[]{continuation}, (proxy, m, a) -> {
                if (m.getDeclaringClass() == Object.class) return objectMethod(proxy, m, a);
                if (m.getParameterCount() == 1 && m.getReturnType() == void.class) { // resumeWith(result)
                    deliver(done, cb, convertReceive(a[0]));
                    return null;
                }
                if (m.getParameterCount() == 0 && !m.getReturnType().isPrimitive()
                        && m.getReturnType() != String.class) { // getContext()
                    return coroutineContext(m.getReturnType());
                }
                return objectMethod(proxy, m, a);
            });
            armTimeout(done, cb, TIMEOUT_MS);
            Object ret = receive.invoke(service(luckyApi), args[0], args[1], args[2], args[3], cont);
            if (!isSuspendedMarker(ret)) deliver(done, cb, convertReceive(ret));
        } catch (Throwable t) {
            finish(done, cb, failure(t));
        }
    }

    /** رقم الغرفة المفتوحة حالياً بواجهة التطبيق (st.e().b.getRoomId())، أو 0 إذا برا الغرف. */
    long currentRoom() throws Exception {
        Object state = getRoomState.invoke(null);
        if (state == null) return 0L;
        Object info = roomStateClass.getField("b").get(state);
        if (info == null) return 0L;
        Object id = call(info, "getRoomId");
        return id instanceof Number ? ((Number) id).longValue() : 0L;
    }

    long myUid() throws Exception {
        Object user = getUser.invoke(null);
        Object id = call(user, "f");
        return id instanceof Number ? ((Number) id).longValue() : 0L;
    }

    // ---------------------------------------------------------------- WebSocket (اختياري)

    boolean wsAvailable() {
        try {
            wsInit();
            return true;
        } catch (Throwable t) {
            wsError = kind(t);
            return false;
        }
    }

    String wsError() {
        return wsError;
    }

    /** دخول الغرفة بدون واجهة: enterChatRoom. النجاح = errno 0. */
    void enter(long roomId, Callback cb) {
        wsCall("enterChatRoom", roomId, true, cb);
    }

    /** خروج من الغرفة: exitChatRoom. */
    void leave(long roomId, Callback cb) {
        wsCall("exitChatRoom", roomId, false, cb);
    }

    private synchronized void wsInit() throws Exception {
        if (wsReady) return;
        Class<?> request = cls(WS_REQUEST);
        wsRequestCtor = request.getDeclaredConstructor();
        wsRequestCtor.setAccessible(true);
        Class<?> envelope = cls(WS_ENVELOPE);
        wsEnvelopeCtor = envelope.getDeclaredConstructor(byte.class);
        wsEnvelopeCtor.setAccessible(true);
        wsEnvelopeRoute = findMethod(envelope, "r", request, String.class);
        wsPool = findMethod(cls(WS_POOL), "t");
        Class<?> callbackBase = cls(WS_CALLBACK_BASE);
        wsSend = findMethod(cls(WS_CLIENT), "b", request, callbackBase);
        Class<?> callback = cls(WS_CALLBACK);
        wsCallbackCtor = callback.getDeclaredConstructor();
        wsCallbackCtor.setAccessible(true);
        wsVersion = cls(WS_VERSION).getDeclaredField("i");
        wsVersion.setAccessible(true);
        // نعترض ردود callback اللي منشئها نحنا بس، وبنمنع تنفيذ كودها الأصلي (Toast وتسجيل)
        Class<?> es6 = cls("es6");
        hookWs(callback.getDeclaredMethod("d", es6), "d");
        hookWs(callback.getDeclaredMethod("b", String.class), "b");
        wsReady = true;
    }

    private void hookWs(Method m, String kind) {
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (handleWsCallback(param.thisObject, kind, param.args[0])) param.setResult(null);
            }
        });
    }

    /** بيرجع true إذا الـ callback تبعنا (وبيمنع الكود الأصلي). kind: d = رد، b = خطأ. */
    boolean handleWsCallback(Object self, String kind, Object arg) {
        WsCall call = wsCalls.remove(self);
        if (call == null) return false;
        Result result;
        try {
            if ("d".equals(kind)) {
                Object on0 = fieldValue(arg, "b");
                int errno = ((Number) fieldValue(on0, "b")).intValue();
                Object msg = fieldValue(on0, "c");
                result = errno == 0 ? new Result(true, 0, null, "")
                        : new Result(false, errno, null, "ws_rejected " + msg);
            } else {
                result = new Result(false, -1, null, "ws_error " + arg);
            }
        } catch (Throwable t) {
            result = failure(t);
        }
        finish(call.done, call.cb, result);
        return true;
    }

    private void wsCall(String route, long roomId, boolean enter, Callback cb) {
        final AtomicBoolean done = new AtomicBoolean();
        Object callback = null;
        try {
            wsInit();
            JSONObject json = (JSONObject) wsRequestCtor.newInstance();
            json.put("room_id", roomId);
            json.put("os", "android");
            if (enter) json.put("enterType", WS_ENTER_TYPE);
            json.put("appVersion", wsVersion.get(null));
            Object envelope = wsEnvelopeRoute.invoke(wsEnvelopeCtor.newInstance((byte) 0), json, route);
            callback = wsCallbackCtor.newInstance();
            wsCalls.put(callback, new WsCall(done, cb));
            final Object registered = callback;
            main.postDelayed(() -> {
                if (wsCalls.remove(registered) != null && done.compareAndSet(false, true)) {
                    cb.done(new Result(false, CODE_TIMEOUT, null, "timeout"));
                }
            }, WS_TIMEOUT_MS);
            wsSend.invoke(wsPool.invoke(null), envelope, callback);
        } catch (Throwable t) {
            if (callback != null) wsCalls.remove(callback);
            finish(done, cb, failure(t));
        }
    }

    // ---------------------------------------------------------------- تحويل الردود

    private Object service(Class<?> api) throws Exception {
        synchronized (services) {
            Object s = services.get(api);
            if (s == null) {
                s = buildService.invoke(getClient.invoke(null), api);
                services.put(api, s);
            }
            return s;
        }
    }

    private Result parseBox(Object response) {
        try {
            if (!Boolean.TRUE.equals(call(response, "isSuccessful"))) {
                Object c = call(response, "code");
                return new Result(false, c instanceof Number ? ((Number) c).intValue() : -1, null, "http_error");
            }
            Object body = call(response, "body");
            if (body == null) return new Result(false, -1, null, "empty_body");
            if (!Boolean.TRUE.equals(call(body, "isSuccess"))) return rejected(body);
            Object doings = tryCall(body, "getData");
            Object vo = doings == null ? null : tryCall(doings, "getGiftLuckyBoxVO");
            return new Result(true, 200, vo == null ? null : toBox(vo), "");
        } catch (Throwable t) {
            return failure(t);
        }
    }

    private static BoxInfo toBox(Object vo) {
        Object info = tryCall(vo, "getLuckyBoxInfo");
        String uniqueId = str(tryCall(vo, "getUniqueId"));
        String infoId = info == null ? null : str(tryCall(info, "getBoxId"));
        // من لوغ التجربة: uniqueId كان 500 (قيمة العملات) و luckyBoxInfo.boxId كان 7100 (رقم الصندوق الحقيقي)،
        // والاستلام بـ 500 رجّع نتيجة فاضية. فالأولوية لـ luckyBoxInfo.boxId، و uniqueId بديل.
        boolean infoOk = infoId != null && !infoId.isEmpty() && !"0".equals(infoId);
        String id = infoOk ? infoId : uniqueId;
        String alt = uniqueId != null && !uniqueId.equals(id) ? uniqueId : null;
        Object over = tryCall(vo, "getOver");
        if (over == null) over = tryCall(vo, "isOver");
        return new BoxInfo(id,
                (int) number(vo, "getCountdown", -1L),
                number(vo, "getReceiveStartTime", 0L),
                number(vo, "getReceiveEndTime", 0L),
                Boolean.TRUE.equals(over),
                Boolean.TRUE.equals(tryCall(vo, "getLuckyBoxStatus")),
                (int) number(vo, "getReceiveLuckyBoxStatus", -1L),
                info == null ? 0L : number(info, "getRoomUid", 0L),
                info == null ? 0L : number(info, "getRoomId", 0L),
                alt,
                probeServerTime(vo, info));
    }

    /** أسماء محتملة لحقل ساعة السيرفر؛ إذا ما وُجد حقل منطقي بنرجع 0 والموديول بيكمّل بالـ countdown/receiveStartTime. */
    private static final String[] SERVER_TIME_GETTERS = {"getServerTime", "getSysTime", "getSystemTime",
            "getCurrentTime", "getNowTime", "getNow", "getTimestamp", "getCurrentTimeMillis"};

    private static long probeServerTime(Object vo, Object info) {
        Object[] targets = {vo, info};
        for (Object target : targets) {
            if (target == null) continue;
            for (String getter : SERVER_TIME_GETTERS) {
                long v = number(target, getter, 0L);
                if (v > 1_000_000_000L && v < 100_000_000_000L) v *= 1000L; // ثواني ← ميلي ثانية
                if (v > 1_500_000_000_000L && v < 4_000_000_000_000L) return v;
            }
        }
        return 0L;
    }

    /** الصندوق انستلم (من هالحساب أو انتهى): "تم استلام صندوق الحظ/المال" أو "لقد تلقيت صندوق الحظ": حالة نهائية. */
    static boolean isReceivedMessage(String error) {
        if (error == null) return false;
        return error.contains("تم استلام صندوق") || error.contains("تلقيت صندوق") || error.contains("تم استلام الصندوق");
    }

    private Result convertReceive(Object value) {
        try {
            if (value == null) return new Result(false, -1, null, "null_result");
            if (value instanceof Throwable) return failure((Throwable) value);
            if (!"com.rif.star.api.entity.ApiServiceResult".equals(value.getClass().getName())) {
                // غلاف فشل Kotlin (Result.Failure) بيحمل Throwable بحقل
                for (Field f : value.getClass().getDeclaredFields()) {
                    if (Throwable.class.isAssignableFrom(f.getType()) && !Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object t = f.get(value);
                        if (t instanceof Throwable) return failure((Throwable) t);
                    }
                }
                return new Result(false, -1, null, "unexpected_result " + value.getClass().getName());
            }
            if (Boolean.TRUE.equals(call(value, "isSuccess"))) {
                return new Result(true, 200, tryCall(value, "getData"), "");
            }
            return rejected(value);
        } catch (Throwable t) {
            return failure(t);
        }
    }

    private static Result rejected(Object apiResult) {
        int code = (int) number(apiResult, "getCode", -1L);
        if (code == 0) code = (int) number(apiResult, "getErrno", -1L);
        return new Result(false, code, null, "server_rejected " + str(tryCall(apiResult, "getMessage")));
    }

    /**
     * حالة نتيجة الاستلام. التطبيق (LuckyBoxOpenDialogFragment) بيعتبر القيم 2 و3 و4 نتيجة فاضية
     * (LuckyBoxResultEmptyDialogFragment) وغيرها نتيجة فيها مكافأة (LuckyBoxResultDialogFragment).
     */
    static int receiveStatus(Object data) {
        return data == null ? -1 : (int) number(data, "getReceiveLuckyBoxStatus", -1L);
    }

    static boolean isEmptyReceive(Object data) {
        int s = receiveStatus(data);
        return s == 2 || s == 3 || s == 4;
    }

    /** ملخّص قصير للمكافأة (للإشعار والسجل). */
    static String rewardSummary(Object data) {
        if (data == null) return "?";
        long gold = number(data, "getGoldNum", 0L);
        long gifts = number(data, "getGiftNum", 0L);
        Object type = tryCall(data, "getGiftType");
        StringBuilder b = new StringBuilder();
        if (gold > 0) b.append("عملات=").append(gold);
        if (gifts > 0) b.append(b.length() > 0 ? " " : "").append("هدايا=").append(gifts)
                .append(type == null ? "" : " (" + type + ")");
        if (b.length() == 0) b.append("بدون مكافأة");
        return b.append(" [status=").append(receiveStatus(data)).append("]").toString();
    }

    /** وصف قصير لحقول الرد (للسجل). */
    static String describe(Object o) {
        if (o == null) return "null";
        StringBuilder b = new StringBuilder();
        for (Field f : o.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            Class<?> t = f.getType();
            if (!(t.isPrimitive() || t == String.class)) continue;
            try {
                f.setAccessible(true);
                if (b.length() > 0) b.append(' ');
                b.append(f.getName()).append('=').append(f.get(o));
            } catch (Throwable ignored) {
                // حقل ما بنقدر نقراه
            }
        }
        return b.toString();
    }

    private Object coroutineContext(Class<?> type) {
        try {
            Class<?> empty = cls(EMPTY_CONTEXT);
            if (type.isAssignableFrom(empty)) return findSingleton(empty);
        } catch (Throwable ignored) {
            // منبني سياق فاضي بالـ Proxy
        }
        if (!type.isInterface()) return null;
        return Proxy.newProxyInstance(cl, new Class<?>[]{type}, (px, m, a) -> {
            if (m.getDeclaringClass() == Object.class) return objectMethod(px, m, a);
            Class<?> r = m.getReturnType();
            if (m.getParameterCount() == 2) return a[0];      // fold(initial, op)
            if (r.isInstance(px)) return px;                  // plus / minusKey
            if (r == boolean.class) return false;
            if (r.isPrimitive()) return 0;
            return null;                                      // get(key)
        });
    }

    private static boolean isSuspendedMarker(Object ret) {
        if (ret == null) return false;
        Class<?> c = ret.getClass();
        return c.isEnum() || (c.getSuperclass() != null && c.getSuperclass().isEnum());
    }

    // ---------------------------------------------------------------- أدوات

    private void deliver(AtomicBoolean done, Callback cb, Result result) {
        if (done.compareAndSet(false, true)) main.post(() -> cb.done(result));
    }

    private void finish(AtomicBoolean done, Callback cb, Result result) {
        deliver(done, cb, result);
    }

    private void armTimeout(AtomicBoolean done, Callback cb, long ms) {
        main.postDelayed(() -> {
            if (done.compareAndSet(false, true)) cb.done(new Result(false, CODE_TIMEOUT, null, "timeout"));
        }, ms);
    }

    /** كود السيرفر من استثناء الشبكة إذا موجود (getCode أو code). */
    private static Result failure(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        int code = -1;
        Object c = tryCall(t, "getCode");
        if (c == null) c = tryCall(t, "code");
        if (c instanceof Number) code = ((Number) c).intValue();
        return new Result(false, code, null, kind(t));
    }

    private static Object objectMethod(Object proxy, Method m, Object[] a) {
        switch (m.getName()) {
            case "toString":
                return "RexaBagLocalCallback";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return a != null && a.length > 0 && proxy == a[0];
            default:
                return null;
        }
    }

    private static Object findSingleton(Class<?> c) throws Exception {
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == c) {
                f.setAccessible(true);
                Object v = f.get(null);
                if (v != null) return v;
            }
        }
        throw new NoSuchFieldException("singleton of " + c.getName());
    }

    private static Object fieldValue(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... types) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // نكمّل لسوبر كلاس
            }
        }
        return c.getMethod(name, types);
    }

    static Object call(Object target, String name) throws Exception {
        Method m = null;
        for (Class<?> k = target.getClass(); k != null && m == null; k = k.getSuperclass()) {
            try {
                m = k.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
                // نكمّل لسوبر كلاس
            }
        }
        if (m == null) m = target.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }

    static Object tryCall(Object target, String name) {
        if (target == null) return null;
        try {
            return call(target, name);
        } catch (Throwable t) {
            return null;
        }
    }

    static long number(Object target, String name, long fallback) {
        Object v = tryCall(target, name);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof CharSequence) {
            try {
                return Long.parseLong(v.toString().trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    static String kind(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName();
    }

    private Class<?> cls(String name) throws ClassNotFoundException {
        return Class.forName(name, false, cl);
    }
}
