package be.enrosed.inbox.gmail;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The gate every Gmail call of a mailbox passes, the sync and the screens together (round 7). Google answers 429 "too
 * many concurrent requests for user" far below its quota: a sync tick that reads conversation after conversation
 * while a screen asks for thirty pictures at once is enough. So only a few calls per mailbox are out at the same
 * time, and when Google names a wait (Retry-After) no read or label change of that mailbox goes out until it is
 * over; a send only ever takes its slot. The gate also remembers for a few seconds that Google kept refusing, so the
 * calls of a screen do not each try again in turn.
 *
 * A slot is held for one HTTP call, never across calls: a tick takes one for each read and gives it back before its
 * pause, so a person's call is in line behind single calls, never behind a tick. The line is first come, first served.
 * Waiting happens on the calling thread and is always bounded by the caller; callers never wait inside a transaction.
 */
final class GmailGate {
    /** Google's wait is kept for everyone at most this long: after it a call may find out for itself. */
    private static final long LONGEST_QUIET_NANOS = TimeUnit.SECONDS.toNanos(60);
    /** How long after a call gave up on Google a person's call is tried once only. */
    private static final long REFUSED_NANOS = TimeUnit.SECONDS.toNanos(10);

    /** One call's place at the gate; given back exactly once. */
    static final class Slot {
        private final Semaphore slots;

        private Slot(Semaphore slots) {
            this.slots = slots;
        }

        void leave() {
            slots.release();
        }
    }

    private static final class Lane {
        final Semaphore slots;
        /** System.nanoTime() before which no call goes out. */
        final AtomicLong quietUntil = new AtomicLong(System.nanoTime());
        /** System.nanoTime() until which Google counts as refusing: a call gave up on it and none was answered since. */
        volatile long refusedUntil = System.nanoTime();

        Lane(int permits) {
            this.slots = new Semaphore(permits, true);
        }
    }

    private final int permits;
    private final Map<Long, Lane> lanes = new ConcurrentHashMap<>();

    GmailGate(int permits) {
        this.permits = Math.max(1, permits);
    }

    /**
     * Waits for a slot, at most patienceNanos. Throws RATE_LIMITED without having called Google when no slot came
     * free in time, or when Google's own wait for this mailbox lasts longer than the caller can stand in line.
     * keepsQuiet: false for a send, which only takes its slot: what Google asked of the reads is not asked of it.
     */
    Slot enter(long mailboxId, long patienceNanos, boolean keepsQuiet) throws InterruptedException {
        Lane lane = lanes.computeIfAbsent(mailboxId, id -> new Lane(permits));
        long deadline = System.nanoTime() + Math.max(0, patienceNanos);
        while (true) {
            long now = System.nanoTime();
            long quiet = keepsQuiet ? lane.quietUntil.get() - now : 0;
            if (quiet > 0) {
                if (quiet > deadline - now) {
                    throw new GmailException(GmailException.Code.RATE_LIMITED, false, 0, GmailException.REASON_PAUSED,
                            Duration.ofNanos(quiet));
                }
                TimeUnit.NANOSECONDS.sleep(quiet);
                continue;
            }
            if (!lane.slots.tryAcquire(Math.max(0, deadline - now), TimeUnit.NANOSECONDS)) {
                throw new GmailException(GmailException.Code.RATE_LIMITED, false, 0, GmailException.REASON_BUSY, null);
            }
            if (!keepsQuiet || lane.quietUntil.get() - System.nanoTime() <= 0) return new Slot(lane.slots);
            /* Google asked for a wait while this call stood in line: back in line behind it. */
            lane.slots.release();
        }
    }

    /** Google named a wait for this mailbox: no call of it goes out before then. */
    void quiet(long mailboxId, Duration wait) {
        if (wait == null || wait.isNegative() || wait.isZero()) return;
        Lane lane = lanes.computeIfAbsent(mailboxId, id -> new Lane(permits));
        long until = System.nanoTime() + Math.min(wait.toNanos(), LONGEST_QUIET_NANOS);
        lane.quietUntil.accumulateAndGet(until, (old, later) -> later - old > 0 ? later : old);
    }

    /**
     * A call of this mailbox gave up on Google (a limit, Google down), all its tries used. For a short while a
     * person's call is then tried once and not again: a screen that needs ten calls must not wait ten times.
     */
    void refused(long mailboxId) {
        lanes.computeIfAbsent(mailboxId, id -> new Lane(permits)).refusedUntil = System.nanoTime() + REFUSED_NANOS;
    }

    /** Google answered a call of this mailbox: it is not refusing any more. */
    void answered(long mailboxId) {
        Lane lane = lanes.get(mailboxId);
        if (lane != null && lane.refusedUntil - System.nanoTime() > 0) lane.refusedUntil = System.nanoTime();
    }

    boolean refusedLately(long mailboxId) {
        Lane lane = lanes.get(mailboxId);
        return lane != null && lane.refusedUntil - System.nanoTime() > 0;
    }
}
