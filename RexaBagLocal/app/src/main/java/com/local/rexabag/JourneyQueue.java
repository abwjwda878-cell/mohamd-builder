package com.local.rexabag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * طابور الرحلات. حدث بانر صندوق الحظ (LuckyBoxHeadLineBean) بيعطينا الغرفة والصندوق، فكل رحلة = صندوق:
 * اجلب حالة الصندوق والعدّاد، استنى، طالب (ودخول الغرفة اختياري). مفتاح الرحلة room:box بيمنع التكرار.
 */
final class JourneyQueue {

    static final class Task implements Comparable<Task> {
        final long room;
        final long roomUid;
        final String box;
        final long startAt;
        /** بينحدّث بعد جلب الصندوق (موعد الجاهزية + هامش). */
        long deadline;

        Task(long room, long roomUid, String box, long startAt, long deadline) {
            this.room = room;
            this.roomUid = roomUid;
            this.box = box;
            this.startAt = startAt;
            this.deadline = deadline;
        }

        String key() {
            return JourneyQueue.key(room, box);
        }

        @Override
        public int compareTo(Task o) {
            return Long.compare(startAt, o.startAt);
        }
    }

    static final long QUEUE_TTL_MS = 60_000L;
    static final int MAX_QUEUE = 16;
    private static final int SEEN_LIMIT = 256;

    /** نفس الغرفة ما منبلّش فيها رحلة جديدة قبل هالمدة (الحدث بيجي عدة مرات بنفس اللحظة). */
    static final long ROOM_COOLDOWN_MS = 8_000L;

    private final PriorityQueue<Task> queue = new PriorityQueue<>();
    private final Set<String> seen = new LinkedHashSet<>();
    private final java.util.Map<Long, Long> lastOffer = new java.util.HashMap<>();
    private Task active;

    static String key(long room, String box) {
        return room + ":" + box;
    }

    /**
     * حدث جديد. التكرار بيتمنع بالغرفة (مو برقم الصندوق، لأنو uniqueId بالبانر مو دايماً رقم الصندوق الحقيقي).
     * رقم الصندوق الحقيقي بيجي من queryRoomAll، وهناك بيتسجّل بـ markSeen والـ prefs.
     */
    boolean offer(long room, long roomUid, String hint, long now) {
        if (room <= 0 || queue.size() >= MAX_QUEUE) return false;
        if (active != null && active.room == room) return false;
        for (Task t : queue) {
            if (t.room == room) return false;
        }
        Long last = lastOffer.get(room);
        if (last != null && now - last < ROOM_COOLDOWN_MS) return false;
        if (lastOffer.size() > 256) lastOffer.clear();
        lastOffer.put(room, now);
        queue.add(new Task(room, roomUid, hint == null ? "" : hint, now, now + QUEUE_TTL_MS));
        return true;
    }

    boolean isSeen(String key) {
        return seen.contains(key);
    }

    /** مطالبة يدوية من واجهة التطبيق: ما منكرر نفس الصندوق. */
    void markSeen(String key) {
        if (seen.size() >= SEEN_LIMIT) {
            List<String> drop = new ArrayList<>(seen);
            for (int i = 0; i < SEEN_LIMIT / 2; i++) seen.remove(drop.get(i));
        }
        seen.add(key);
    }

    Task next(long now) {
        if (active != null) return active;
        List<Task> expired = new ArrayList<>();
        Task best = null;
        for (Task t : queue) {
            if (t.deadline <= now) {
                expired.add(t);
            } else if (t.startAt <= now && (best == null || t.compareTo(best) < 0)) {
                best = t;
            }
        }
        queue.removeAll(expired);
        if (best != null) {
            queue.remove(best);
            active = best;
        }
        return active;
    }

    void complete(Task task) {
        if (active == task) active = null;
    }

    boolean hasWork() {
        return active != null || !queue.isEmpty();
    }

    long nextWakeAt() {
        long at = Long.MAX_VALUE;
        for (Task t : queue) at = Math.min(at, Math.min(t.startAt, t.deadline));
        return at;
    }

    void clearWaiting() {
        queue.clear();
    }

    int size() {
        return queue.size() + (active != null ? 1 : 0);
    }
}
