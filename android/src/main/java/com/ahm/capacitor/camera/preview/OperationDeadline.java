package com.ahm.capacitor.camera.preview;

/**
 * Framework-free bookkeeping for the start-up budget of a pending {@code start()} or
 * {@code flip()}.
 *
 * <p>The budget belongs to the <em>operation</em>, not to a preview session. It is measured once,
 * from the moment the call is accepted, and it is keyed by the operation's kind and admission
 * sequence number. Replacing the preview session underneath a pending call - a further surface
 * request, the fallback to the reduced use-case set, a viewport rebind - neither re-arms nor extends
 * it, so retries can never stretch what the caller waits for.
 *
 * <p>The class holds no timer. The owner schedules a wake-up for {@link #remainingMs(Entry)} and,
 * when it fires, asks {@link #isExpired(Entry)}; a wake-up for an entry that has been settled or
 * superseded finds {@link #owns(Entry)} false and does nothing. Time comes from an injected
 * monotonic clock, which is what makes "not extended" testable on the JVM.
 *
 * <p>All methods are synchronized and never call out.
 */
class OperationDeadline {

    /** The two operations that wait for a first preview frame. */
    enum Kind {
        START,
        FLIP
    }

    /** Monotonic milliseconds; {@code SystemClock.elapsedRealtime()} in production. */
    interface Clock {
        long nowMs();
    }

    /** One admitted operation. Immutable: a transfer of the operation does not touch it. */
    static final class Entry {

        final Kind kind;
        /** Admission sequence number, unique for the life of the owning {@link OperationDeadline}. */
        final long sequence;
        final long admittedAtMs;
        final long expiresAtMs;

        Entry(Kind kind, long sequence, long admittedAtMs, long expiresAtMs) {
            this.kind = kind;
            this.sequence = sequence;
            this.admittedAtMs = admittedAtMs;
            this.expiresAtMs = expiresAtMs;
        }

        @Override
        public String toString() {
            return "Entry{" + kind + "#" + sequence + ", admittedAt=" + admittedAtMs + ", expiresAt=" + expiresAtMs + "}";
        }
    }

    private final Clock clock;
    private final long budgetMs;
    private long lastSequence = 0L;
    private Entry start;
    private Entry flip;

    OperationDeadline(Clock clock, long budgetMs) {
        if (clock == null) {
            throw new IllegalArgumentException("clock is required");
        }
        if (budgetMs <= 0) {
            throw new IllegalArgumentException("budget must be positive");
        }
        this.clock = clock;
        this.budgetMs = budgetMs;
    }

    long getBudgetMs() {
        return budgetMs;
    }

    /**
     * Records that an operation was accepted now. Its deadline is fixed here and nowhere else.
     *
     * <p>An entry of the same kind that is still armed is replaced; the plugin never accepts a
     * second start or flip while one is pending, so that only happens when the owner did not cancel
     * the earlier one, and its wake-up then finds {@link #owns(Entry)} false.
     */
    synchronized Entry admit(Kind kind) {
        long now = clock.nowMs();
        Entry entry = new Entry(kind, ++lastSequence, now, now + budgetMs);
        if (kind == Kind.START) {
            start = entry;
        } else {
            flip = entry;
        }
        return entry;
    }

    /** @return the armed entry of {@code kind}, or null when that operation is not waiting. */
    synchronized Entry get(Kind kind) {
        return kind == Kind.START ? start : flip;
    }

    synchronized boolean isArmed(Kind kind) {
        return get(kind) != null;
    }

    /** @return true while {@code entry} is the armed entry of its kind. */
    synchronized boolean owns(Entry entry) {
        if (entry == null) {
            return false;
        }
        Entry armed = get(entry.kind);
        return armed != null && armed.sequence == entry.sequence;
    }

    /** @return milliseconds until {@code entry} expires, never negative; 0 for a null entry. */
    synchronized long remainingMs(Entry entry) {
        if (entry == null) {
            return 0L;
        }
        return Math.max(0L, entry.expiresAtMs - clock.nowMs());
    }

    /** @return true when {@code entry} is still armed and its budget has run out. */
    synchronized boolean isExpired(Entry entry) {
        return owns(entry) && clock.nowMs() >= entry.expiresAtMs;
    }

    /**
     * Disarms the operation of {@code kind} because it settled - resolved, rejected, cancelled or
     * timed out.
     *
     * @return true when an entry was armed and is now gone
     */
    synchronized boolean cancel(Kind kind) {
        if (kind == Kind.START) {
            boolean armed = start != null;
            start = null;
            return armed;
        }
        boolean armed = flip != null;
        flip = null;
        return armed;
    }

    /** Disarms everything, for pause, stop and destruction. */
    synchronized void cancelAll() {
        start = null;
        flip = null;
    }

    @Override
    public synchronized String toString() {
        return "OperationDeadline{start=" + start + ", flip=" + flip + "}";
    }
}
