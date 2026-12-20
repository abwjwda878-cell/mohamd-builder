package com.local.rexabag;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.function.Consumer;

import de.robv.android.xposed.XSharedPreferences;

/**
 * مزامنة Firebase Realtime Database عبر REST مباشرة (HttpURLConnection بدون أي مكتبة).
 * كل شي على HandlerThread خاص، فما بيلمس خيط الواجهة ولا مسار الاستلام.
 *
 * - كل 4 ثواني: GET /control.json (فيه enabled و restart_trigger) ← تشغيل/إيقاف/إعادة تهيئة.
 * - عند كل استلام ناجح: POST /results.json + PATCH /accounts/{pkgKey} (زيادة ذرّية بالسيرفر).
 * - كل دقيقتين: نبضة /status/{pkgKey} (lastSeen بوقت السيرفر) + بطارية /device/battery.
 *
 * مفاتيح Firebase ما بتقبل النقطة، فاسم الحزمة بيتحوّل: com.rifstar.ars → com_rifstar_ars.
 */
final class FirebaseSync {

    static final String MODULE_PKG = "com.local.rexabag";
    static final String CONFIG_PREFS = "config";
    static final String KEY_URL = "fb_url";
    static final String KEY_AUTH = "fb_auth";
    static final String VERSION = "1.8";
    /** رابط افتراضي وقت البناء (اختياري): مثال https://my-project-default-rtdb.firebaseio.com */
    static final String DEFAULT_URL = "";

    static final long POLL_MS = 4_000L;
    static final long HEARTBEAT_MS = 120_000L;
    private static final int MAX_PENDING = 200;
    private static final long[] RETRY_MS = {2_000L, 5_000L, 15_000L, 30_000L, 60_000L};

    interface Listener {
        /** مستدعى على الخيط الرئيسي عند تغيّر /control/enabled (وعند أول قراءة). */
        void onEnabled(boolean enabled);

        /** مستدعى على الخيط الرئيسي عند تغيّر /control/restart_trigger. */
        void onRestart(String trigger);

        /** /control/pingOffsetMs (مقصوص بين -150 و +100). */
        void onPingOffset(long ms);

        /** /control/autoRestart (افتراضي true). */
        void onAutoRestart(boolean enabled);

        /** /control/closeMini: إغلاق الغرفة المصغّرة بعد كل مهمة (افتراضي true). */
        void onCloseMini(boolean enabled);
    }

    interface StateProvider {
        boolean enabled();

        String stage();

        /** نهاية استراحة "كثرة التشغيل" (ms بساعة الجهاز) أو 0. */
        long cooldownUntil();
    }

    private static final class Pending {
        boolean loss;
        final long room;
        final String box;
        final long gold;
        final int status;
        final long at;
        boolean resultDone;
        boolean accountDone;

        Pending(long room, String box, long gold, int status, long at) {
            this.room = room;
            this.box = box;
            this.gold = gold;
            this.status = status;
            this.at = at;
        }
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final String pkg;
    private final String pkgKey;
    private final Consumer<String> log;
    private final Handler main;
    private final Listener listener;
    private final StateProvider state;
    private final Handler worker;
    private final ArrayDeque<Pending> pending = new ArrayDeque<>();
    private final Runnable flushRunnable = this::flush;

    private volatile String baseUrl = "";
    private volatile String auth = "";
    private XSharedPreferences xsp;
    private Boolean lastEnabled;
    private Long lastPingOffset;
    private Boolean lastAutoRestart;
    private Boolean lastCloseMini;
    private long lastPollAt;
    private long lastBeatAt;
    private int pollCount;
    private int pollFailures;
    private int beatFailures;
    private int retryStep;
    private boolean configWarned;
    private int generation;

    FirebaseSync(Context context, SharedPreferences prefs, String pkg, Consumer<String> log, Handler main,
                 Listener listener, StateProvider state) {
        this.context = context;
        this.prefs = prefs;
        this.pkg = pkg;
        this.pkgKey = pkg.replace('.', '_');
        this.log = log;
        this.main = main;
        this.listener = listener;
        this.state = state;
        HandlerThread thread = new HandlerThread("rexa-firebase");
        thread.start();
        this.worker = new Handler(thread.getLooper());
    }

    // ---------------------------------------------------------------- تحكم

    boolean configured() {
        return !baseUrl.isEmpty();
    }

    void start() {
        worker.post(this::begin);
    }

    /** إعادة تهيئة كاملة: بيلغي كل المؤقتات ويبدأ من جديد (إعادة التنشيط عن بُعد). */
    void restart() {
        worker.post(() -> {
            generation++;
            worker.removeCallbacksAndMessages(null);
            begin();
        });
    }

    /** تغيّر الإعدادات من واجهة الموديول أو من نافذة التطبيق. */
    void reconfigure() {
        restart();
    }

    /** بيستدعيه الـ Watchdog: إذا تأخرت المؤقتات بسبب النوم/التجميد بنعيد تشغيلها فوراً. */
    void kick() {
        worker.post(() -> {
            long now = SystemClock.elapsedRealtime();
            boolean pollOverdue = now - lastPollAt > POLL_MS * 5;
            boolean beatOverdue = now - lastBeatAt > HEARTBEAT_MS + 30_000L;
            if (pollOverdue || beatOverdue) {
                log.accept("fb_kick poll_overdue=" + pollOverdue + " beat_overdue=" + beatOverdue);
                generation++;
                worker.removeCallbacksAndMessages(null);
                schedulePoll(0L);
                scheduleBeat(beatOverdue ? 0L : Math.max(0L, HEARTBEAT_MS - (now - lastBeatAt)));
            }
            if (!pending.isEmpty()) flush();
        });
    }

    private void begin() {
        loadConfig();
        log.accept("fb_started configured=" + configured() + " key=" + pkgKey);
        lastPollAt = SystemClock.elapsedRealtime();
        lastBeatAt = SystemClock.elapsedRealtime();
        schedulePoll(500L);
        scheduleBeat(3_000L);
        if (!pending.isEmpty()) flush();
    }

    // ---------------------------------------------------------------- الإعدادات

    private void loadConfig() {
        String url = prefs.getString(KEY_URL, "").trim();
        String key = prefs.getString(KEY_AUTH, "").trim();
        if (url.isEmpty()) {
            try {
                if (xsp == null) xsp = new XSharedPreferences(MODULE_PKG, CONFIG_PREFS);
                xsp.reload();
                url = xsp.getString(KEY_URL, "").trim();
                key = xsp.getString(KEY_AUTH, "").trim();
            } catch (Throwable t) {
                // XSharedPreferences مو متوفرة: منكمّل بالإعداد المحلي أو الافتراضي
            }
        }
        if (url.isEmpty()) url = DEFAULT_URL;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (!url.isEmpty() && !url.startsWith("http")) url = "https://" + url;
        if (!url.equals(baseUrl)) log.accept("fb_config url=" + (url.isEmpty() ? "(none)" : url) + " auth=" + !key.isEmpty());
        baseUrl = url;
        auth = key;
    }

    // ---------------------------------------------------------------- قراءة الأوامر

    private void schedulePoll(long delay) {
        final int g = generation;
        worker.postDelayed(() -> {
            if (g == generation) poll(g);
        }, delay);
    }

    private void poll(int g) {
        lastPollAt = SystemClock.elapsedRealtime();
        try {
            if (pollCount++ % 5 == 0) loadConfig(); // كل ~20 ثانية: التقاط تغيّر الرابط
            if (!configured()) {
                if (!configWarned) {
                    configWarned = true;
                    log.accept("fb_not_configured (حدّد رابط Firebase من إعدادات REXA أو زر ⚙ بالتطبيق)");
                }
            } else {
                configWarned = false;
                String body = request("GET", "/control", (String) null);
                if (pollFailures > 0) log.accept("fb_poll_recovered after_failures=" + pollFailures);
                pollFailures = 0;
                handleControl(body);
            }
        } catch (Throwable t) {
            if (pollFailures++ % 15 == 0) log.accept("fb_poll_failed type=" + OfficialApi.kind(t) + " msg=" + t.getMessage());
        } finally {
            if (g == generation) schedulePoll(POLL_MS);
        }
    }

    private void handleControl(String body) throws JSONException {
        if (body == null || body.isEmpty() || "null".equals(body.trim())) return;
        JSONObject o = new JSONObject(body);
        Boolean v = parseBool(o.opt("enabled"));
        if (v != null && !v.equals(lastEnabled)) {
            lastEnabled = v;
            final boolean fv = v;
            log.accept("fb_control enabled=" + fv);
            main.post(() -> listener.onEnabled(fv));
        }
        if (o.has("pingOffsetMs") && !o.isNull("pingOffsetMs")) {
            long v = Math.round(o.optDouble("pingOffsetMs", -45));
            v = Math.max(-150L, Math.min(100L, v));
            if (lastPingOffset == null || lastPingOffset != v) {
                lastPingOffset = v;
                final long fv = v;
                log.accept("fb_control pingOffsetMs=" + fv);
                main.post(() -> listener.onPingOffset(fv));
            }
        }
        Boolean ar = parseBool(o.opt("autoRestart"));
        if (ar != null && !ar.equals(lastAutoRestart)) {
            lastAutoRestart = ar;
            final boolean far = ar;
            main.post(() -> listener.onAutoRestart(far));
        }
        Boolean cm = parseBool(o.opt("closeMini"));
        if (cm != null && !cm.equals(lastCloseMini)) {
            lastCloseMini = cm;
            final boolean fcm = cm;
            main.post(() -> listener.onCloseMini(fcm));
        }
        if (o.has("restart_trigger") && !o.isNull("restart_trigger")) {
            final String trigger = String.valueOf(o.opt("restart_trigger"));
            String seen = prefs.getString("fb_restart_seen", null);
            if (seen == null) {
                prefs.edit().putString("fb_restart_seen", trigger).apply(); // أول مرة: ما منعمل شي
            } else if (!seen.equals(trigger)) {
                prefs.edit().putString("fb_restart_seen", trigger).apply();
                log.accept("fb_control restart_trigger=" + trigger);
                main.post(() -> listener.onRestart(trigger));
            }
        }
    }

    private static Boolean parseBool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() != 0;
        if (o instanceof CharSequence) {
            String s = o.toString().trim().toLowerCase(Locale.US);
            if (s.equals("true") || s.equals("1") || s.equals("on")) return true;
            if (s.equals("false") || s.equals("0") || s.equals("off")) return false;
        }
        return null;
    }

    // ---------------------------------------------------------------- النتائج

    /** مستدعى عند نجاح استلام (أي خيط). بيتخزّن بطابور محلي ويُرسل مع إعادة محاولة تلقائية. */
    void reportResult(long room, String box, long gold, int status) {
        final Pending p = new Pending(room, box, gold, status, System.currentTimeMillis());
        worker.post(() -> {
            if (pending.size() >= MAX_PENDING) pending.pollFirst();
            pending.addLast(p);
            flush();
        });
    }

    /** خسارة صندوق (نتيجة فاضية status=3 أو فات الصندوق): بيزيد losses بـ /accounts/{pkg}. */
    void reportLoss(long room, String box, int status) {
        final Pending p = new Pending(room, box, 0L, status, System.currentTimeMillis());
        p.loss = true;
        p.resultDone = true; // الخسارة ما بتنكتب بـ /results
        worker.post(() -> {
            if (pending.size() >= MAX_PENDING) pending.pollFirst();
            pending.addLast(p);
            flush();
        });
    }

    /** إرسال حالة الحساب فوراً (مثلاً عند دخول/خروج استراحة "كثرة التشغيل"). */
    void sendStatusNow() {
        worker.post(() -> {
            try {
                if (configured()) sendStatus();
            } catch (Throwable t) {
                log.accept("fb_status_failed type=" + OfficialApi.kind(t) + " msg=" + t.getMessage());
            }
        });
    }

    private void scheduleFlush(long delay) {
        worker.removeCallbacks(flushRunnable);
        worker.postDelayed(flushRunnable, delay);
    }

    private void flush() {
        if (pending.isEmpty()) return;
        if (!configured()) {
            scheduleFlush(15_000L);
            return;
        }
        boolean failed = false;
        Iterator<Pending> it = pending.iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            try {
                if (!p.resultDone) {
                    request("POST", "/results", resultJson(p));
                    p.resultDone = true;
                }
                if (!p.accountDone) {
                    request("PATCH", "/accounts/" + pkgKey, accountJson(p));
                    p.accountDone = true;
                }
                it.remove();
                log.accept((p.loss ? "fb_loss_sent" : "fb_result_sent") + " room=" + p.room + " box=" + p.box
                        + " gold=" + p.gold);
            } catch (Throwable t) {
                failed = true;
                log.accept("fb_result_failed type=" + OfficialApi.kind(t) + " msg=" + t.getMessage()
                        + " queued=" + pending.size());
                break;
            }
        }
        if (failed) {
            retryStep = Math.min(retryStep + 1, RETRY_MS.length - 1);
            scheduleFlush(RETRY_MS[retryStep]);
        } else {
            retryStep = 0;
        }
    }

    private JSONObject resultJson(Pending p) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("packageName", pkg);
        o.put("roomId", p.room);
        o.put("boxId", p.box);
        o.put("gold", p.gold);
        o.put("status", p.status);
        o.put("timestamp", serverTimestamp());
        o.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(p.at)));
        o.put("success", true);
        return o;
    }

    private JSONObject accountJson(Pending p) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("packageName", pkg);
        if (p.loss) {
            o.put("losses", increment(1L));
            o.put("lastLossAt", serverTimestamp());
            return o;
        }
        o.put("gold", increment(p.gold));
        o.put("boxes", increment(1L));
        o.put("wins", increment(1L));
        o.put("lastGold", p.gold);
        o.put("lastAt", serverTimestamp());
        return o;
    }

    private static JSONObject serverTimestamp() throws JSONException {
        return new JSONObject().put(".sv", "timestamp");
    }

    private static JSONObject increment(long n) throws JSONException {
        return new JSONObject().put(".sv", new JSONObject().put("increment", n));
    }

    // ---------------------------------------------------------------- النبضة والبطارية

    private void scheduleBeat(long delay) {
        final int g = generation;
        worker.postDelayed(() -> {
            if (g == generation) beat(g);
        }, delay);
    }

    private void beat(int g) {
        lastBeatAt = SystemClock.elapsedRealtime();
        try {
            if (configured()) {
                sendStatus();
                JSONObject battery = battery();
                if (battery != null) request("PUT", "/device/battery", battery);
                if (beatFailures > 0) log.accept("fb_beat_recovered after_failures=" + beatFailures);
                beatFailures = 0;
            }
        } catch (Throwable t) {
            if (beatFailures++ % 5 == 0) log.accept("fb_beat_failed type=" + OfficialApi.kind(t) + " msg=" + t.getMessage());
        } finally {
            if (g == generation) scheduleBeat(HEARTBEAT_MS);
        }
    }

    private void sendStatus() throws Exception {
        JSONObject o = new JSONObject();
        o.put("lastSeen", serverTimestamp());
        o.put("packageName", pkg);
        o.put("version", VERSION);
        try {
            o.put("enabled", state.enabled());
            o.put("stage", state.stage());
            long cd = state.cooldownUntil();
            o.put("cooldownUntil", cd > System.currentTimeMillis() ? cd : 0L);
        } catch (Throwable ignored) {
            // معلومات إضافية فقط
        }
        request("PATCH", "/status/" + pkgKey, o);
    }

    private JSONObject battery() {
        try {
            Intent i = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return null;
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return null;
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL || plugged != 0;
            JSONObject o = new JSONObject();
            o.put("level", Math.round(level * 100f / scale));
            o.put("charging", charging);
            o.put("plugged", plugged == BatteryManager.BATTERY_PLUGGED_AC ? "ac"
                    : plugged == BatteryManager.BATTERY_PLUGGED_USB ? "usb"
                    : plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless" : "none");
            o.put("temperature", i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
            o.put("by", pkg);
            o.put("updatedAt", serverTimestamp());
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------------------------------------------------------- HTTP

    private String request(String method, String path, JSONObject body) throws IOException {
        return request(method, path, body == null ? null : body.toString());
    }

    private String request(String method, String path, String body) throws IOException {
        String base = baseUrl;
        if (base.isEmpty()) throw new IOException("not_configured");
        String key = auth;
        StringBuilder u = new StringBuilder(base).append(path).append(".json");
        if (!key.isEmpty()) u.append("?auth=").append(URLEncoder.encode(key, "UTF-8"));
        HttpURLConnection c = (HttpURLConnection) new URL(u.toString()).openConnection();
        try {
            c.setConnectTimeout(6_000);
            c.setReadTimeout(10_000);
            c.setUseCaches(false);
            // HttpURLConnection ما بيدعم PATCH: بنستعمل POST + X-HTTP-Method-Override (مدعوم من Firebase)
            if ("PATCH".equals(method)) {
                c.setRequestMethod("POST");
                c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else {
                c.setRequestMethod(method);
            }
            c.setRequestProperty("Accept", "application/json");
            if (body != null) {
                byte[] data = body.getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setFixedLengthStreamingMode(data.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(data);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : readAll(in);
            if (code < 200 || code >= 300) throw new IOException("http_" + code + " " + trim(text));
            return text;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.length() > 120 ? s.substring(0, 120) : s;
    }
}
