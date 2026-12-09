package io.jenkins.plugins.dorametrics.store;

import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Whether the metrics database can be read and written, held in memory only, so anything may ask
 * without waiting on the database. Each side fails from its first failure until its next success,
 * so reads that work never hide writes that fail. Builds that could not be written stay counted
 * after the database works again, until an import that started after them completes or an
 * administrator clears them, because recovery alone does not bring them back.
 */
public final class StoreHealth {

    /** Reads or writes. */
    public enum Side { READ, WRITE }

    /** One side failing: since when, how often, and the last error. */
    public static final class Outage {
        public final long since;
        public final int failures;
        /** The last error as the driver gave it. It can name the file, so administrators only. */
        public final String message;
        /** The SQLite result code of the last error, such as SQLITE_READONLY, or null. */
        public final String code;

        Outage(long since, int failures, String message, String code) {
            this.since = since;
            this.failures = failures;
            this.message = message;
            this.code = code;
        }
    }

    /** Builds that could not be written: how many, and when the first of them was lost. */
    public static final class NotRecorded {
        public final int builds;
        public final long since;
        /** Tells this count from one started after a clear, should both begin in the same millisecond. */
        private final long series;

        NotRecorded(int builds, long since, long series) {
            this.builds = builds;
            this.since = since;
            this.series = series;
        }
    }

    private static final AtomicLong SERIES = new AtomicLong();

    private final AtomicReference<Outage> reads = new AtomicReference<>();
    private final AtomicReference<Outage> writes = new AtomicReference<>();
    private final AtomicReference<NotRecorded> notRecorded = new AtomicReference<>();

    /**
     * Records a failure. Returns whether it began an outage of that side, so the caller logs one
     * trace for the outage rather than one per query. A failure that says nothing about the
     * database, a constraint on one row or an interrupted thread, is not recorded.
     */
    boolean failed(Side side, SQLException e) {
        if (!isOutage(e)) {
            return false;
        }
        long now = System.currentTimeMillis();
        String message = e.getMessage() != null ? e.getMessage() : e.toString();
        String code = code(e);
        Outage before = ref(side).getAndUpdate(o -> o == null
                ? new Outage(now, 1, message, code)
                : new Outage(o.since, o.failures + 1, message, code));
        return before == null;
    }

    /** Records a success. Returns the outage it ended, or null when that side was working. */
    Outage succeeded(Side side) {
        AtomicReference<Outage> ref = ref(side);
        return ref.get() == null ? null : ref.getAndSet(null);
    }

    /** A build that finished could not be written. */
    void buildNotRecorded() {
        long now = System.currentTimeMillis();
        notRecorded.updateAndGet(n -> n == null
                ? new NotRecorded(1, now, SERIES.incrementAndGet())
                : new NotRecorded(n.builds + 1, n.since, n.series));
    }

    /** The outage of reads, or null while they work. */
    public Outage readOutage() {
        return reads.get();
    }

    /** The outage of writes, or null while they work. */
    public Outage writeOutage() {
        return writes.get();
    }

    public boolean isFailing() {
        return reads.get() != null || writes.get() != null;
    }

    /** The builds not recorded, or null when none are missing. */
    public NotRecorded notRecorded() {
        return notRecorded.get();
    }

    public int buildsNotRecorded() {
        NotRecorded n = notRecorded.get();
        return n != null ? n.builds : 0;
    }

    /**
     * An import completed that started at {@code startedAt}, when {@link #notRecorded()} said
     * {@code before}. It walked every build Jenkins still keeps in its window, so the builds lost
     * before it started are not missing any more, as far as Jenkins has them. Builds lost while it
     * ran stay counted.
     */
    public void importCompleted(NotRecorded before, long startedAt) {
        if (before == null) {
            return;
        }
        notRecorded.updateAndGet(n -> {
            if (n == null || n.series != before.series) {
                return n;
            }
            int left = n.builds - before.builds;
            return left > 0 ? new NotRecorded(left, startedAt, n.series) : null;
        });
    }

    /**
     * An administrator has dealt with the builds not recorded. Refused while writes fail, since
     * the count is still growing and the monitor must not go quiet.
     *
     * @return whether the count was cleared
     */
    public boolean clearNotRecorded() {
        if (writes.get() != null) {
            return false;
        }
        notRecorded.set(null);
        return true;
    }

    /** Whether a failure is about the database rather than one row or the calling thread. */
    static boolean isOutage(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof InterruptedException) {
                return false;
            }
        }
        SQLiteException sqlite = sqliteException(e);
        return sqlite == null || (sqlite.getResultCode().code & 0xFF) != SQLiteErrorCode.SQLITE_CONSTRAINT.code;
    }

    private static String code(SQLException e) {
        SQLiteException sqlite = sqliteException(e);
        return sqlite != null ? sqlite.getResultCode().name() : null;
    }

    /** The SQLite error behind {@code e}, which a batch wraps in a BatchUpdateException. */
    private static SQLiteException sqliteException(SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLiteException) {
                return (SQLiteException) t;
            }
        }
        return null;
    }

    private AtomicReference<Outage> ref(Side side) {
        return side == Side.READ ? reads : writes;
    }
}
