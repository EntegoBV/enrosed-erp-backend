package be.enrosed.inbox;

import java.time.Duration;
import java.time.Instant;

/**
 * What a failed sync tick does to its mailbox (round 7). Gmail asks to wait now and then, and a sync that comes back
 * every minute regardless makes that worse: so a mailbox whose tick failed waits 1, 2, 4, 8 and then 15 minutes
 * before the next one, and starts from zero again after a tick that worked. A hiccup is no news: the Dutch sentence
 * about it reaches a screen (Mailbox.syncProblem) only when the third tick in a row failed too.
 * The row is changed in the caller's transaction.
 */
public final class SyncBackoff {
    private SyncBackoff() {}

    /** From this many failed ticks in a row the mailbox says so on a screen. */
    public static final int SHOWN_AFTER = 3;
    private static final Duration LONGEST = Duration.ofMinutes(15);
    /**
     * Rounds start a fixed time apart and a wait is counted from the start of the round that failed: without this
     * breath the round exactly one minute later would find itself a few milliseconds early and be skipped as well.
     */
    private static final Duration BREATH = Duration.ofSeconds(2);

    /** How many ticks failed in a row now, and the moment before which no tick is tried by itself. */
    public record Outcome(int failures, Instant retryAt) {}

    /**
     * Counts one more failed tick. round: when the sync round of the failed tick began; asked: how long Google asked
     * to wait (Retry-After), when it said so: the wait is never shorter than that.
     */
    public static Outcome failed(InboxMailboxEntity row, String dutch, Duration asked, Instant round, Instant now) {
        int failures = (row.syncFailures == null ? 0 : Math.max(0, row.syncFailures)) + 1;
        Duration wait = waitAfter(failures);
        Instant retryAt = (round == null ? now : round).plus(wait).minus(BREATH);
        /* A tick that failed late in a long round still waits at least half its time from now. */
        Instant soonest = now.plus(wait.dividedBy(2));
        if (soonest.isAfter(retryAt)) retryAt = soonest;
        if (asked != null && !asked.isNegative()) {
            Instant google = now.plus(asked.compareTo(LONGEST) > 0 ? LONGEST : asked);
            if (google.isAfter(retryAt)) retryAt = google;
        }
        row.syncFailures = failures;
        row.syncRetryAt = retryAt;
        if (failures >= SHOWN_AFTER) row.lastSyncError = dutch;
        row.updatedAt = now;
        return new Outcome(failures, retryAt);
    }

    /** A tick ran to its end: the count and the wait are gone. */
    public static void succeeded(InboxMailboxEntity row) {
        row.syncFailures = null;
        row.syncRetryAt = null;
    }

    /** Whether a mailbox still waits out a failed tick at this moment. */
    public static boolean waiting(Instant retryAt, Instant now) {
        return retryAt != null && retryAt.isAfter(now);
    }

    /** The sentence for a screen: only for a connected mailbox whose ticks keep failing, else null. */
    public static String problem(InboxMailboxEntity row) {
        boolean failing = InboxMailboxEntity.CONNECTED.equals(row.status) && row.syncFailures != null
                && row.syncFailures >= SHOWN_AFTER;
        return failing ? row.lastSyncError : null;
    }

    /** 1, 2, 4, 8 minutes, then 15. */
    static Duration waitAfter(int failures) {
        if (failures >= 5) return LONGEST;
        return Duration.ofMinutes(1L << Math.max(0, failures - 1));
    }
}
