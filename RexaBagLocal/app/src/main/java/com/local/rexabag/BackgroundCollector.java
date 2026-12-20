package com.local.rexabag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;

import java.util.Map;
import java.util.function.Consumer;

/**
 * المحرك: لكل صندوق حظ (من بانر LuckyBoxHeadLine) رحلة بدون واجهة:
 *
 *   fetching -> waiting -> [entering] -> claiming -> [leaving]
 *
 * - fetching: GET activity/queryRoomAll لنعرف العدّاد (بانر الصندوق ما بيحمل الوقت).
 * - waiting: منستنى لحد الجاهزية (ReadyAlarm بيصحّي بالضبط).
 * - entering/leaving (اختياري، وضع WS): دخول الغرفة enterChatRoom قبل الاستلام بـ WS_LEAD_MS والخروج بعده.
 *   مطفي افتراضياً (آمن): الاستلام لحاله. فعّله بضغطة طويلة على الزر إذا السيرفر رفض الاستلام من برا الغرفة.
 * - كل محاولة استلام بتتسجّل بالـ prefs قبل الطلب (بتنمسح بعد 48 ساعة)، فما منكرر نفس الصندوق.
 */
final class BackgroundCollector {

    static final String PREF_WS = "ws_enter";
    private static final String ATTEMPT = "attempt:";
    private static final String COUNT = "attempt_count";
    private static final long ATTEMPT_TTL_MS = 48 * 3600_000L;
    private static final long FAST_TICK_MS = 250L;
    private static final long SLOW_TICK_MS = 1_000L;
    private static final long IDLE_TICK_MAX_MS = 5_000L;
    private static final long CALLBACK_WARN_MS = 20_000L;
    /** قبل الجاهزية بقديش منبلّش الدخول بوضع WS. */
    private static final long WS_LEAD_MS = 1_000L;
    /** تهيئة الصندوق (جلب التفاصيل وتحديث المعرّفات وساعة السيرفر) قبل انتهاء العدّاد بهالمدة. */
    private static final long PREWARM_MS = 1_500L;
    /** إذا ما وصل أي حدث/رد لهالمدة، الـ Watchdog بيعيد تنشيط الخدمة والجلسة. */
    private static final long STALE_MS = 120_000L;
    /**
     * جدول المحاولات بالنسبة للحظة انتهاء المؤقت (openAt): أول تنفيذ بعد الانتهاء بـ 30ms (ما في تنفيذ مبكّر)،
     * وبعدها الإعادات عند +180 و+330 و+500 و+750 و+1000ms (أول ثانيتين). لو طلع الرد متأخر عن موعد المحاولة
     * التالية بتنطلق مباشرةً بدون انتظار إضافي.
     */
    // 1.5: الفواصل الصغيرة (100ms) غالباً بتعمل throttle من السيرفر (500) وبتأخّر النجاح لثواني، فرجّعنا فواصل >= 500ms.
    private static final long[] SCHEDULE_REL_MS = {0L, 140L, 320L, 600L, 1_000L};
    /** إزاحة أول طلب عن نهاية العدّاد (ms)، من /control/pingOffsetMs. سالب = قبل النهاية. المجال -150..+100. */
    static volatile long pingOffsetMs = -45L;
    /** مرّ أكتر من هالمدة بلا أي حدث/نبضة: تنظيف كاش + إعادة تشغيل ذاتية (Watchdog). */
    private static final long SELF_RESTART_IDLE_MS = 300_000L;

    static void setPingOffset(long ms) {
        pingOffsetMs = Math.max(-150L, Math.min(100L, ms));
    }

    private static long scheduleOffset(int i) {
        return pingOffsetMs + SCHEDULE_REL_MS[i];
    }
    /** احتياط بعد انتهاء الجدول السريع (نسبةً لآخر رد): 1s ثم 2s. إذا ظهر throttle من السيرفر (500) كبّرها. */
    private static final long[] RETRY_TAIL_DELAYS_MS = {1_500L, 2_500L};
    /**
     * إذا ما قدرنا نثق بـ receiveStartTime (ساعة الجهاز مو منضبطة مع السيرفر) منعتمد على countdown (ثواني مقصوصة).
     * الوقت الحقيقي بين countdown وcountdown+1s، فبنبلّش من الحد الأدنى (0) والمحاولات السريعة (+30..+1000ms)
     * بتغطّي الكسر. كانت القيمة القديمة 1000ms، وهاد اللي كان بيأخّر الاستلام لحد ثانية بعد ظهور «فتح».
     * إذا لاحظت رفض (500) كتير قبل الفتح كبّرها (مثلاً 300).
     */
    static final long COUNTDOWN_FALLBACK_MS = 0L;
    /** أقصى فرق مقبول بين receiveStartTime وcountdown لنعتبر الساعة منضبطة: كسر الثانية المقصوص + هامش. */
    private static final long CLOCK_DIFF_MIN_MS = -500L;
    private static final long CLOCK_DIFF_MAX_MS = 1_500L;
    /** أول تنفيذ بعد انتهاء المؤقت بهالمدة (بدل الانطلاق قبل الفتح). */
    
    /** فحص الغرفة بعد الدخول: لا نعيده لنفس الغرفة قبل هالمدة. */
    private static final long ROOM_PROBE_COOLDOWN_MS = 3_000L;
    private static final long MAX_WAIT_MS = 2 * 3600_000L;

    private final Handler main;
    private final SharedPreferences prefs;
    private final Consumer<String> log;
    private final JourneyQueue queue = new JourneyQueue();
    private final ReadyAlarm readyAlarm;
    private final OfficialApi api;
    private final BackgroundHost host;
    private final Runnable tickRunnable = this::onScheduled;

    private JourneyQueue.Task task;
    private String stage = "idle";
    private String terminal = "";
    private long operationStart;
    private long readyAt;
    /** لحظة انتهاء المؤقت (elapsedRealtime) للصندوق الحالي؛ جدول المحاولات نسبةً إليها. */
    private long openAt;
    /** لحظة إرسال طلب queryRoomAll (elapsedRealtime): منعوّض نصف زمن الرحلة لأن countdown انحسب عند السيرفر. */
    private long fetchSentAt;
    private int claimRetries;
    /** قيم الاستلام الحقيقية من queryRoomAll (بانر الصندوق ما بيعطي رقم الصندوق ولا roomUid بشكل موثوق). */
    private String claimBox;
    private String altBox;
    private boolean altTried;
    private boolean useAlt;
    private long claimRoomUid;
    private long claimRoomId;
    private boolean enabled;
    private boolean halted;
    private boolean adapterVerified;
    private boolean scheduled;
    private boolean cancelled;
    private boolean wsMode;
    private boolean wsEntered;
    private boolean wsTried;
    private boolean cleanupFailed;
    /** التهيئة المسبقة (-1s) انعملت لهالمهمة. */
    private boolean prewarmed;
    /** قفل الإرسال المزدوج: طلب استلام واحد بالجو بنفس الوقت (Single-Flight). */
    private boolean claimInFlight;
    /** الدخول لغرفة WS ردّ بنجاح (لو لأ، الخروج بيتم بدون حجب المهمة). */
    private boolean wsJoined;
    private long lastActivityAt = SystemClock.elapsedRealtime();
    private long lastReactivateAt;
    private final Watchdog watchdog;
    private long lastProbeRoom;
    private long lastProbeAt;

    BackgroundCollector(Context context, ClassLoader cl, Handler main, SharedPreferences prefs,
                        Consumer<String> log) throws Exception {
        this.main = main;
        this.prefs = prefs;
        prefs.edit().remove("cooldown_until").apply(); // الاستراحة ملغاة: ننظّف أي حالة قديمة
        this.log = log;
        this.readyAlarm = new ReadyAlarm(main, context);
        this.api = new OfficialApi(cl, main);
        this.host = new BackgroundHost(context, cl, main, this::inAnyRoom, log);
        this.watchdog = new Watchdog(context, main, log, this::onWatchdog);
        pruneAttempts();
        log.accept("bg_adapter_ready http_ws_lucky_box=true");

        // اختبار ذاتي بدون أي طلب للسيرفر
        OfficialApi.Result v = api.verify();
        adapterVerified = v.success;
        log.accept("bg_bridge_selftest success=" + v.success + " info=" + v.data + " error=" + v.error
                + " requests_sent=0");
        if (!adapterVerified) halt("bg_bridge_selftest_failed");
    }

    // ---------------------------------------------------------------- واجهة عامة

    void setEnabled(boolean value) {
        enabled = value;
        if (value) {
            if (halted) return;
            host.setWanted(true);
            watchdog.start();
            schedule();
            return;
        }
        readyAlarm.cancel();
        queue.clearWaiting();
        cancelled = true;
        boolean keep = RexaBagManager.keepAliveForRemote() && !halted;
        if (keep) {
            // التحكم عن بُعد مفعّل: منبقي الخدمة والـ Watchdog شغّالين حتى نقدر نستقبل أمر "تشغيل"
            host.setWanted(true);
            watchdog.start();
        } else {
            watchdog.stop();
        }
        if (task == null) {
            if (!keep) host.setWanted(false);
        } else if ("waiting".equals(stage)) {
            finish("disabled");
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    boolean isHalted() {
        return halted;
    }

    /** وضع دخول الغرفة (متل Yo: دخول ثم استلام ثم خروج). افتراضياً شغّال، وبتقدر تطفيه بالضغطة الطويلة. */
    boolean wsMode() {
        return prefs.getBoolean(PREF_WS, true);
    }

    /** بيبدّل وضع دخول الغرفة (WebSocket) ويرجّع القيمة الجديدة. */
    boolean toggleWsMode() {
        boolean value = !wsMode();
        prefs.edit().putBoolean(PREF_WS, value).apply();
        log.accept("bg_ws_mode value=" + value);
        return value;
    }

    String status() {
        if (halted) return "متوقف (راجع السجل)";
        if (!enabled) return "مطفي";
        if (!adapterVerified) return "عم يتحقق…";
        if (task != null) return "صندوق " + task.key() + ": " + stage;
        return "عم يراقب (" + queue.size() + " بالطابور)";
    }

    int attemptCount() {
        return prefs.getInt(COUNT, 0);
    }

    /** حدث بانر صندوق حظ. */
    void event(long room, long roomUid, String box, long now) {
        noteActivity();
        if (!enabled || halted) return;
        if (queue.offer(room, roomUid, box, now)) {
            log.accept("bg_queued key=" + JourneyQueue.key(room, box) + " roomUid=" + roomUid);
            // المؤقّت الخامل ممكن يكون مجدول بعد 5 ثواني: منلغيه ومنبلّش فوراً (مهم للصناديق الفورية)
            main.removeCallbacks(tickRunnable);
            scheduled = false;
            schedule();
        }
    }

    /**
     * المستخدم دخل غرفة (مثلاً بآخر ثواني العدّاد 00:06): البانر ممكن يكون وصل قبل دخوله أو ما يوصل أبداً،
     * فنجلب حالة الصندوق مباشرة (queryRoomAll) وإذا في صندوق فعّال منجهّزه بالخلفية بقيمه الحقيقية
     * (boxId و roomUid و roomId)، فأول محاولة ما تنبعت بمعرّف ناقص أو غلط (status=3).
     */
    void roomEntered(long room) {
        noteActivity();
        if (!enabled || halted || !adapterVerified || room <= 0 || task != null) return;
        long now = SystemClock.elapsedRealtime();
        if (room == lastProbeRoom && now - lastProbeAt < ROOM_PROBE_COOLDOWN_MS) return;
        lastProbeRoom = room;
        lastProbeAt = now;
        api.fetchBox(room, r -> {
            if (!enabled || halted || task != null) return;
            if (!r.success || !(r.data instanceof OfficialApi.BoxInfo)) return;
            OfficialApi.BoxInfo b = (OfficialApi.BoxInfo) r.data;
            if (b.over || b.boxId == null || b.boxId.isEmpty()) return;
            String realKey = JourneyQueue.key(room, b.boxId);
            if (queue.isSeen(realKey) || prefs.contains(ATTEMPT + realKey)) return;
            log.accept("bg_room_entry_box room=" + room + " " + b);
            event(room, b.roomUid, b.boxId, SystemClock.elapsedRealtime());
        });
    }

    /** المستخدم فتح الصندوق بنفسه من واجهة التطبيق: ما منكرره. */
    void recordManual(String key) {
        queue.markSeen(key);
        log.accept("manual_or_official_submit key=" + key);
    }

    /**
     * إعادة تهيئة كاملة (أمر عن بُعد): بيلغي المهمة الحالية والمنبّهات، بيصفّر الأقفال العالقة (halted/cleanup/WakeLock)،
     * وبيعيد تشغيل الخدمة الأمامية والـ Watchdog. ما بيمسح سجل المحاولات (ATTEMPT) حتى ما نكرر صندوق.
     */
    void reinitialize(String reason) {
        log.accept("bg_reinit reason=" + reason + " task=" + (task != null) + " stage=" + stage + " halted=" + halted);
        readyAlarm.cancel();
        main.removeCallbacks(tickRunnable);
        scheduled = false;
        queue.clearWaiting();
        if (task != null) {
            try {
                queue.complete(task);
            } catch (Throwable ignored) {
                // نكمّل التصفير
            }
        }
        task = null;
        stage = "idle";
        terminal = "";
        cancelled = false;
        halted = false;
        cleanupFailed = false;
        wsEntered = false;
        wsJoined = false;
        wsTried = false;
        prewarmed = false;
        claimInFlight = false;
        claimRetries = 0;
        claimBox = null;
        altBox = null;
        altTried = false;
        useAlt = false;
        host.releaseOperation();
        watchdog.stop();
        boolean keep = enabled || RexaBagManager.keepAliveForRemote();
        host.setWanted(keep);
        if (keep) {
            host.restartService();
            watchdog.start();
            noteActivity();
        }
        if (enabled) schedule();
    }

    // ---------------------------------------------------------------- المراقبة (Watchdog)

    private void noteActivity() {
        lastActivityAt = SystemClock.elapsedRealtime();
    }

    /** كل 90 ثانية (منبّه دقيق + WakeLock ثانية): إذا صمت أكتر من دقيقتين منعيد تنشيط الخدمة والجلسة. */
    private void onWatchdog() {
        RexaBagManager.kickSync(); // مؤقتات Firebase (poll/نبضة) بتنعاد إذا تأخرت بسبب النوم
        if (halted || (!enabled && !RexaBagManager.keepAliveForRemote())) return;
        long now = SystemClock.elapsedRealtime();
        long idle = now - lastActivityAt;
        log.accept("bg_watchdog_tick idle_ms=" + idle + " stage=" + stage + " task=" + (task != null)
                + " host_ready=" + host.ready());
        if (enabled && idle > SELF_RESTART_IDLE_MS && RexaBagManager.selfRestart("idle_" + (idle / 1000L) + "s")) {
            return;
        }
        if (idle > STALE_MS && now - lastReactivateAt >= STALE_MS) {
            lastReactivateAt = now;
            log.accept("bg_watchdog_stale idle_ms=" + idle + " (reactivating session)");
            host.reactivate("stale_" + (idle / 1000L) + "s", idle);
            try {
                api.currentRoom(); // فحص خفيف للجلسة (بدون طلب شبكة)
            } catch (Exception e) {
                log.accept("bg_watchdog_session_probe_failed type=" + OfficialApi.kind(e));
            }
        } else if (!host.ready()) {
            host.reactivate("host_not_ready", idle);
        }
        // إعادة ضبط المنبّهات/الجدولة بعد أي تجميد: ما في شي بيضيع بصمت
        if (task != null && "waiting".equals(stage)) {
            armReady();
        } else if (task == null && queue.hasWork()) {
            schedule();
        }
    }

    // ---------------------------------------------------------------- الجدولة

    private void schedule() {
        if (scheduled || halted || (!enabled && task == null)) return;
        scheduled = true;
        main.postDelayed(tickRunnable, nextDelay());
    }

    private long nextDelay() {
        long now = SystemClock.elapsedRealtime();
        if (task == null) {
            long wake = queue.nextWakeAt();
            if (wake == Long.MAX_VALUE) return IDLE_TICK_MAX_MS;
            return Math.max(FAST_TICK_MS, Math.min(IDLE_TICK_MAX_MS, wake - now));
        }
        if ("waiting".equals(stage) && readyAt - now > 2_000L) return SLOW_TICK_MS;
        return FAST_TICK_MS;
    }

    private void onScheduled() {
        scheduled = false;
        try {
            tick();
        } catch (Throwable t) {
            log.accept("bg_error type=" + OfficialApi.kind(t));
            finish("adapter_error");
        }
        if (task != null || (enabled && queue.hasWork())) schedule();
    }

    // ---------------------------------------------------------------- الرحلة

    private void tick() {
        if (task == null) {
            if (!enabled || !adapterVerified || !host.ready()) return;
            task = queue.next(SystemClock.elapsedRealtime());
            if (task == null) return;
            cancelled = false;
            wsMode = wsMode();
            wsEntered = false;
            wsTried = false;
            wsJoined = false;
            prewarmed = false;
            claimInFlight = false;
            cleanupFailed = false;
            claimRetries = 0;
            claimBox = null;
            altBox = null;
            altTried = false;
            useAlt = false;
            terminal = "";
            log.accept("bg_start key=" + task.key() + " ws_mode=" + wsMode);
            stage("fetching");
            JourneyQueue.Task t = task;
            fetchSentAt = SystemClock.elapsedRealtime();
            api.fetchBox(t.room, r -> onFetched(t, r));
            return;
        }

        if (!"waiting".equals(stage)) {
            if ("entering".equals(stage)) {
                // دخول WS ما بيحجب الاستلام: عند الموعد منستلم حتى لو الدخول لسا ما رد (كان بيأخّر الاستلام ~7 ثواني)
                if (enabled && !cancelled && SystemClock.elapsedRealtime() >= readyAt) startClaim();
                return;
            }
            if (SystemClock.elapsedRealtime() - operationStart > CALLBACK_WARN_MS && !cancelled) {
                cancelled = true;
                log.accept("bg_operation_slow stage=" + stage + " key=" + task.key()
                        + " (المهلة بـ OfficialApi رح تنهيها)");
            }
            return;
        }
        if (cancelled || !enabled) {
            finish("disabled");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (readyAt - now < 10 * 60_000L && !host.operationLockHeld()) host.holdForOperation(readyAt - now);
        if (now >= task.deadline) {
            finish("expired_before_claim");
            return;
        }
        // تهيئة الصندوق قبل الفتح بثانية: جلب التفاصيل بالخلفية (بدون ما تحجب الاستلام)
        if (claimRetries == 0 && !prewarmed && readyAt - now <= Math.max(PREWARM_MS, wsMode ? WS_LEAD_MS : 0L)) {
            prewarmed = true;
            startPrewarm();
        }
        // وضع WS: ندخل الغرفة قبل الاستلام بـ WS_LEAD_MS (مرة وحدة)، إذا ما إنت داخل غرفة تانية
        if (wsMode && !wsTried && readyAt - now <= WS_LEAD_MS) {
            wsTried = true;
            if (startWsEnter()) return;
        }
        if (now < readyAt) return;
        startClaim();
    }

    /** بيرجع true إذا بلّش دخول WS (والمتابعة بالـ callback). */
    private boolean startWsEnter() {
        try {
            long current = api.currentRoom();
            if (current != 0) {
                log.accept("bg_ws_skip reason=" + (current == task.room ? "already_in_room" : "user_in_other_room"));
                return false;
            }
        } catch (Exception e) {
            log.accept("bg_ws_skip reason=current_room_error type=" + OfficialApi.kind(e));
            return false;
        }
        if (!api.wsAvailable()) {
            log.accept("bg_ws_skip reason=ws_unavailable error=" + api.wsError());
            return false;
        }
        stage("entering");
        wsEntered = true; // مو متأكدين إذا انضمينا، فمنطلع احتياطاً
        JourneyQueue.Task t = task;
        // منبّه الاستلام بموعده بغض النظر عن رد الدخول (المهلة 15 ثانية كانت بتأخّر أول محاولة لـ +7 ثواني)
        armClaimAlarm(t);
        api.enter(t.room, r -> {
            if (task != t) return;
            logResult("ws_enter", r);
            if (r.success) {
                wsJoined = true;
            } else {
                wsEntered = !(r.code > 0); // السيرفر رفض (errno>0): ما في شي نطلع منه
            }
            // رجع الدخول قبل الموعد: منكمّل الانتظار. إذا الاستلام بلّش أصلاً ما منلمس المرحلة
            if ("entering".equals(stage)) {
                stage = "waiting";
                armReady();
                schedule();
            }
        });
        return true;
    }

    /** منبّه دقيق للاستلام عند readyAt أثناء مرحلة الدخول (الدخول ما بيحجب الاستلام). */
    private void armClaimAlarm(JourneyQueue.Task t) {
        readyAlarm.arm(readyAt, () -> {
            if (task != t || !enabled) return;
            if (!"entering".equals(stage) && !"waiting".equals(stage)) return;
            try {
                startClaim();
            } catch (Throwable e) {
                log.accept("bg_deadline_error type=" + OfficialApi.kind(e));
                finish("deadline_adapter_error");
            }
        });
    }

    /**
     * تهيئة الصندوق قبل الفتح بـ PREWARM_MS: queryRoomAll مرة تانية لتحديث المعرّفات (boxId/altId/roomUid) والتأكد
     * إنو الصندوق لسا فعّال، ولمزامنة وقت الفتح مع ساعة السيرفر إذا وردت (serverTime). ما بتحجب الاستلام.
     */
    private void startPrewarm() {
        final JourneyQueue.Task t = task;
        final long sent = SystemClock.elapsedRealtime();
        log.accept("bg_prewarm key=" + t.key() + " lead_ms=" + (readyAt - sent));
        if (!host.operationLockHeld()) host.holdForOperation(Math.max(5_000L, readyAt - sent + 20_000L));
        api.fetchBox(t.room, r -> {
            if (task != t || claimRetries > 0 || "claiming".equals(stage) || "leaving".equals(stage)) return;
            logResult("prewarm", r);
            if (!r.success || !(r.data instanceof OfficialApi.BoxInfo)) return;
            OfficialApi.BoxInfo b = (OfficialApi.BoxInfo) r.data;
            log.accept("bg_prewarm_box key=" + t.key() + " " + b);
            if (b.over && ("waiting".equals(stage) || "entering".equals(stage))) {
                finish("box_over");
                return;
            }
            if (b.boxId != null && !b.boxId.isEmpty()) {
                claimBox = b.boxId;
                altBox = b.altId;
            }
            if (b.roomUid > 0) claimRoomUid = b.roomUid;
            if (b.roomId > 0) claimRoomId = b.roomId;
            long recv = SystemClock.elapsedRealtime();
            if (b.serverTime > 0 && b.receiveStartTime > 0) {
                long oneWay = Math.max(0L, Math.min(1_500L, (recv - sent) / 2));
                long startMs = b.receiveStartTime > 100_000_000_000L ? b.receiveStartTime : b.receiveStartTime * 1000L;
                long newOpen = recv - oneWay + Math.max(0L, startMs - b.serverTime);
                if (Math.abs(newOpen - openAt) > 5L) {
                    log.accept("bg_prewarm_resync key=" + t.key() + " delta_ms=" + (newOpen - openAt));
                    openAt = newOpen;
                    readyAt = Math.max(recv, newOpen + scheduleOffset(0));
                    if ("entering".equals(stage)) armClaimAlarm(t);
                    else if ("waiting".equals(stage)) armReady();
                }
            }
        });
    }

    /** ميزة الاستراحة ملغاة: الحسابات دايماً نشطة. */
    long cooldownUntil() {
        return 0L;
    }

    private void startClaim() {
        if (claimInFlight) return; // Single-Flight: ما منرسل طلب تاني قبل ما يرد الأول
        readyAlarm.cancel();
        prewarmed = true;
        claimInFlight = true;
        String attemptKey = ATTEMPT + JourneyQueue.key(task.room, claimBox);
        if (claimRetries == 0) {
            if (prefs.contains(attemptKey)) {
                finish("already_attempted");
                return;
            }
            // نسجّل المحاولة قبل الطلب، فحتى لو التطبيق كرش ما منكرر نفس الصندوق
            long journalStart = SystemClock.elapsedRealtime();
            // apply() بدل commit(): القيمة بتنشاف بالذاكرة فوراً (contains)، وكتابة القرص بالخلفية، فما بنأخّر الطلب
            prefs.edit()
                    .putLong(attemptKey, System.currentTimeMillis())
                    .putInt(COUNT, prefs.getInt(COUNT, 0) + 1)
                    .apply();
            log.accept("bg_journal_ms=" + (SystemClock.elapsedRealtime() - journalStart));
        }
        stage("claiming");
        // بإعادة المحاولة الأولى منجرّب المعرّف البديل (luckyBoxInfo.boxId) إذا كان مختلف عن uniqueId
        String boxToUse = useAlt && altBox != null ? altBox : claimBox;
        log.accept("bg_claim_started key=" + task.key() + " box=" + boxToUse + " roomUid=" + claimRoomUid
                + " roomId=" + claimRoomId + " interface_opened=false"
                + " invoke_drift_ms=" + (SystemClock.elapsedRealtime() - readyAt)
                + " after_timer_ms=" + (SystemClock.elapsedRealtime() - openAt) + " retry=" + claimRetries);
        JourneyQueue.Task t = task;
        api.claim(claimRoomUid, claimRoomId, boxToUse, r -> onClaimed(t, r));
    }

    private void onFetched(JourneyQueue.Task t, OfficialApi.Result r) {
        if (task != t) return;
        logResult("fetch", r);
        if (!r.success) {
            finish("fetch_failed_" + r.code);
            return;
        }
        if (cancelled) {
            finish("cancelled_after_fetch");
            return;
        }
        if (!(r.data instanceof OfficialApi.BoxInfo)) {
            finish("box_not_found");
            return;
        }
        OfficialApi.BoxInfo box = (OfficialApi.BoxInfo) r.data;
        log.accept("bg_box key=" + t.key() + " " + box);
        if (box.boxId == null || box.boxId.isEmpty()) {
            finish("box_without_id");
            return;
        }
        if (box.over) {
            finish("box_over");
            return;
        }
        claimBox = box.boxId;
        altBox = box.altId;
        claimRoomUid = box.roomUid > 0 ? box.roomUid : t.roomUid;
        claimRoomId = box.roomId > 0 ? box.roomId : t.room;
        String realKey = JourneyQueue.key(t.room, claimBox);
        if (queue.isSeen(realKey)) {
            finish("already_handled"); // استلمته يدوي أو عالجناه قبل
            return;
        }
        if (prefs.contains(ATTEMPT + realKey)) {
            finish("already_attempted");
            return;
        }
        queue.markSeen(realKey);
        long now = SystemClock.elapsedRealtime();
        // countdown انحسب عند السيرفر وقت معالجة الطلب (تقريباً بنص زمن الرحلة)، فمنحسب من هديك اللحظة
        long oneWay = fetchSentAt > 0 ? Math.max(0L, Math.min(1_500L, (now - fetchSentAt) / 2)) : 0L;
        long waitMs = remainingMs(box, System.currentTimeMillis() - oneWay);
        if (waitMs > MAX_WAIT_MS) {
            finish("countdown_too_long");
            return;
        }
        // انتهاء المؤقت = openAt، وأول تنفيذ بعده بـ +30ms (لا تنفيذ مبكّر)
        openAt = now - oneWay + Math.max(0L, waitMs);
        readyAt = Math.max(now, openAt + scheduleOffset(0));
        t.deadline = readyAt + 30_000L;
        stage = "waiting";
        log.accept("bg_room_ready key=" + t.key() + " remaining_ms=" + waitMs + " one_way_ms=" + oneWay
                + " server_clock=" + (box.serverTime > 0));
        armReady();
    }

    private void onClaimed(JourneyQueue.Task t, OfficialApi.Result r) {
        if (task != t) return;
        claimInFlight = false;
        logResult("claim", r);
        boolean empty = r.success && OfficialApi.isEmptyReceive(r.data);
        if (r.success && !empty) {
            log.accept("bg_reward key=" + t.key() + " " + OfficialApi.describe(r.data));
            host.notice("صندوق " + t.key(), "تم الاستلام: " + OfficialApi.rewardSummary(r.data));
            RexaBagManager.onClaimSuccess(t.room, claimBox, r.data);
            finish("success");
            return;
        }
        if (empty) {
            // السيرفر ردّ 200 بس بنتيجة فاضية (status 2/3/4)، متل ما بيعتبرها التطبيق نفسه
            log.accept("bg_claim_empty key=" + t.key() + " status=" + OfficialApi.receiveStatus(r.data)
                    + " " + OfficialApi.describe(r.data));
        }
        // "كثرة التشغيل": ما في استراحة ولا توقف. بنسجّلها بس وبنكمّل جدول المحاولات الطبيعي.
        if (!r.success && r.error != null && r.error.contains("كثرة التشغيل")) {
            log.accept("bg_claim_rate_limited_ignored key=" + t.key() + " retry=" + claimRetries);
        }
        // "تم استلام صندوق الحظ/المال" أو "لقد تلقيت صندوق الحظ": حالة نهائية، لا إعادة محاولة (والـ WakeLock بيتحرر بـ bg_terminal)
        if (!r.success && OfficialApi.isReceivedMessage(r.error)) {
            log.accept("bg_claim_already_received key=" + t.key() + " retry=" + claimRetries);
            RexaBagManager.onClaimLoss(t.room, claimBox, 0);
            finish("already_received");
            return;
        }
        int nextRetry = claimRetries + 1; // رقم إعادة المحاولة القادمة
        int tailIdx = nextRetry - SCHEDULE_REL_MS.length;
        if ((nextRetry < SCHEDULE_REL_MS.length || tailIdx < RETRY_TAIL_DELAYS_MS.length)
                && r.code != OfficialApi.CODE_TIMEOUT) {
            long nowE = SystemClock.elapsedRealtime();
            long delay = nextRetry < SCHEDULE_REL_MS.length
                    ? Math.max(0L, openAt + scheduleOffset(nextRetry) - nowE)
                    : RETRY_TAIL_DELAYS_MS[tailIdx];
            claimRetries++;
            // المعرّف البديل بس مرة وحدة، وبس إذا النتيجة فاضية (المعرّف الأساسي ممكن يكون غلط)
            useAlt = empty && altBox != null && !altTried;
            if (useAlt) altTried = true;
            readyAt = nowE + delay;
            t.deadline = Math.max(t.deadline, readyAt + 10_000L);
            log.accept("bg_claim_retry attempt=" + claimRetries + " delay_ms=" + delay + " use_alt=" + useAlt);
            stage = "waiting";
            armReady();
            return;
        }
        if (empty) RexaBagManager.onClaimLoss(t.room, claimBox, OfficialApi.receiveStatus(r.data));
        finish(empty ? "empty_result_" + OfficialApi.receiveStatus(r.data) : "claim_error_" + r.code);
    }

    /**
     * الوقت الباقي بالميلي ثانية. الأولوية للعدّاد (ثواني)، وإذا ما إجا فمن receiveStartTime.
     * وحدة العدّاد مو مؤكدة 100%: قيمة أكبر من ساعتين بنعتبرها ميلي ثانية.
     */
    static long remainingMs(OfficialApi.BoxInfo b) {
        return remainingMs(b, System.currentTimeMillis());
    }

    /**
     * الوقت الباقي لفتح الصندوق بالميلي ثانية.
     * - countdown رقم صحيح مقصوص (59 بدل 59.2)، فلو اعتمدنا عليه لحاله منطلع قبل الفتح بحوالي 200 ملي ثانية.
     * - receiveStartTime وقت الفتح المطلق (ميلي ثانية): أدق. منثق فيه إذا طابق countdown (فرق أقل من ثانيتين)،
     *   يعني ساعة الجهاز منضبطة مع السيرفر.
     * - إذا ما طابق، منرجع للـ countdown مع ثانية أمان (بدل ما نطلع مبكر).
     * وحدة countdown ثواني، وقيمة أكبر من ساعتين بنعتبرها ميلي ثانية.
     */
    static long remainingMs(OfficialApi.BoxInfo b, long wallNow) {
        // ساعة السيرفر بحزمة البيانات: المدة لوقت الفتح = receiveStartTime - serverTime، بدون أي تأثير لساعة الهاتف
        if (b.serverTime > 0 && b.receiveStartTime > 0) {
            long startMs = b.receiveStartTime > 100_000_000_000L ? b.receiveStartTime : b.receiveStartTime * 1000L;
            return Math.max(0L, startMs - b.serverTime);
        }
        long byCountdown = -1L;
        if (b.countdown > 0) {
            long c = b.countdown;
            byCountdown = c > 7200 ? c : c * 1000L;
        }
        long byStart = Long.MIN_VALUE;
        if (b.receiveStartTime > 0) {
            long startMs = b.receiveStartTime > 100_000_000_000L ? b.receiveStartTime : b.receiveStartTime * 1000L;
            byStart = startMs - wallNow;
        }
        // receiveStartTime أدق (بالميلي ثانية)، بس منثق فيه إذا ساعة الجهاز منضبطة: الفرق عن countdown لازم يكون
        // ضمن كسر الثانية المقصوص. غير هيك ساعة الجهاز مزاحة، وبنعتمد على countdown (من الحد الأدنى).
        if (byStart != Long.MIN_VALUE) {
            long diff = byCountdown < 0 ? 0L : byStart - byCountdown;
            if (byCountdown < 0 || (diff >= CLOCK_DIFF_MIN_MS && diff <= CLOCK_DIFF_MAX_MS)) {
                return Math.max(0L, byStart);
            }
        }
        if (byCountdown >= 0) return byCountdown + COUNTDOWN_FALLBACK_MS;
        return 0L;
    }

    private void armReady() {
        if (task == null || !enabled || cancelled) return;
        JourneyQueue.Task t = task;
        long remaining = Math.max(0L, readyAt - SystemClock.elapsedRealtime());
        // WakeLock مؤقت من ضبط المؤقت لحد bg_terminal: يمنع النظام من تأخير المنبّه (invoke_drift_ms)
        host.holdForOperation(remaining);
        log.accept("bg_deadline_armed key=" + t.key() + " remaining_ms=" + remaining
                + " op_wakelock=" + host.operationLockHeld());
        // نصحى قبل الجاهزية بثانية (تهيئة + دخول WS)، وبعدها بالضبط للاستلام
        long lead = claimRetries == 0 && (!prewarmed || (wsMode && !wsTried)) ? Math.max(PREWARM_MS, WS_LEAD_MS) : 0L;
        long at = Math.max(SystemClock.elapsedRealtime(), readyAt - lead);
        readyAlarm.arm(at, () -> {
            if (task != t || !"waiting".equals(stage) || cancelled || !enabled) return;
            try {
                tick();
            } catch (Throwable e) {
                log.accept("bg_deadline_error type=" + OfficialApi.kind(e));
                finish("deadline_adapter_error");
            }
            if (task == t && "waiting".equals(stage)) armReady();
            schedule();
        });
    }

    // ---------------------------------------------------------------- التنظيف

    private void finish(String outcome) {
        if (task == null || "leaving".equals(stage)) return;
        readyAlarm.cancel();
        claimInFlight = false;
        terminal = outcome;
        if (wsEntered && wsJoined) {
            stage("leaving");
            leaveWs(task, 0);
        } else if (wsEntered) {
            // الدخول ما تأكد (timeout/ws_error): خروج احتياطي بالخلفية بدون حجب المهمة (كان بياخد ~30 ثانية)
            final long room = task.room;
            wsEntered = false;
            try {
                api.leave(room, r -> log.accept("bg_ws_leave_async success=" + r.success + " code=" + r.code));
            } catch (Throwable ignored) {
                // ما في شي نعمله
            }
            complete(outcome);
        } else {
            complete(outcome);
        }
    }

    /**
     * خروج من الغرفة (exitChatRoom) مع إعادة محاولة وحدة. بعكس Yo، إذا ما تأكد الخروج ما منوقف المحرك للأبد:
     * السيرفر بيشيل حضورك لما اتصال الـ WebSocket ينغلق، وتوقيف المحرك أسوأ من حضور عالق مؤقت.
     */
    private void leaveWs(JourneyQueue.Task t, int attempt) {
        api.leave(t.room, r -> {
            if (task != t) return;
            logResult("ws_leave", r);
            if (!r.success && attempt == 0) {
                log.accept("bg_ws_leave_retry");
                main.postDelayed(() -> {
                    if (task == t) leaveWs(t, 1);
                }, 1_500L);
                return;
            }
            wsEntered = false;
            if (!r.success) log.accept("bg_ws_leave_unconfirmed key=" + t.key() + " code=" + r.code);
            complete(terminal);
        });
    }

    private void complete(String outcome) {
        if (task == null) return;
        readyAlarm.cancel();
        log.accept("bg_terminal key=" + task.key() + " outcome=" + outcome
                + " cleanup_confirmed=" + !cleanupFailed);
        host.releaseOperation();
        queue.complete(task);
        task = null;
        stage = "idle";
        // بعد ما خلصت المهمة وطلعنا من الغرفة: بنسكّر الغرفة المصغّرة (إذا ظاهرة) وبنتأكد من تصفير حالة الغرفة
        RexaBagManager.scheduleCloseMini(outcome);
        if (cleanupFailed) {
            // ما منكمّل إذا ما تأكدنا إنو الحساب طلع من الغرفة
            halt("bg_halted reason=cleanup_not_confirmed");
            return;
        }
        if (!enabled && !RexaBagManager.keepAliveForRemote()) host.setWanted(false);
    }

    private void halt(String reason) {
        halted = true;
        watchdog.stop();
        queue.clearWaiting();
        readyAlarm.cancel();
        host.releaseOperation();
        host.setWanted(false);
        log.accept(reason);
    }

    // ---------------------------------------------------------------- أدوات

    private boolean inAnyRoom() {
        try {
            return api.currentRoom() != 0;
        } catch (Exception e) {
            return true; // إذا ما قدرنا نعرف، ما منوقف خدمة التطبيق
        }
    }

    private void stage(String value) {
        stage = value;
        operationStart = SystemClock.elapsedRealtime();
        log.accept("bg_stage key=" + task.key() + " stage=" + value);
    }

    private void logResult(String op, OfficialApi.Result r) {
        noteActivity();
        log.accept("bg_response key=" + task.key() + " operation=" + op + " success=" + r.success
                + " code=" + r.code + " error=" + r.error);
    }

    private void pruneAttempts() {
        long cutoff = System.currentTimeMillis() - ATTEMPT_TTL_MS;
        SharedPreferences.Editor editor = prefs.edit();
        int removed = 0;
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (!e.getKey().startsWith(ATTEMPT)) continue;
            Object v = e.getValue();
            if (!(v instanceof Long) || (Long) v < cutoff) {
                editor.remove(e.getKey());
                removed++;
            }
        }
        if (removed > 0) {
            editor.apply();
            log.accept("bg_attempts_pruned count=" + removed);
        }
    }
}
