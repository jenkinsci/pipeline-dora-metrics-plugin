package io.jenkins.plugins.dorametrics.store;

import jenkins.util.AtmostOneTaskExecutor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Decides once whether Production Stage Pattern matches each stage name and each job name the
 * store holds, in the background, and keeps the answers in the database file next to the rows.
 * Reads only join them, so no read tests a name. One run at a time, on a thread of its own, and
 * any number of triggers while one runs make one more run. A run walks the rows past its marks
 * in id order, tests each name that has no answer yet, and commits the answers with the new marks
 * in one short transaction, so the marks never cover a row whose name has no answer. A run that
 * stops on a busy database or an error starts again after a wait that doubles up to a minute.
 */
final class StageNameClassifier {

    private static final Logger LOGGER = Logger.getLogger(MetricsStore.class.getName());

    /**
     * Raised whenever anything that changes an answer changes: {@link GuardedPattern#NAME_READS},
     * either cap, or the refusal rules. A file whose answers were worked out under another one is
     * reset.
     */
    static final int RULES_VERSION = 1;
    /** The most rows of each kind one run reads and commits at once. */
    static final int BATCH = 5_000;
    /** A batch stops testing names after this much matching, and commits what it has. */
    private static final long MATCHING_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    /** One name tested for longer than this makes the watchdog warn. */
    static final long STUCK_NANOS = TimeUnit.SECONDS.toNanos(10);
    /** How many stage names one pruning transaction deletes. */
    private static final int PRUNE_CHUNK = 1_000;
    private static final long MAX_BACKOFF_MS = 60_000;
    /** How long the database may keep the check waiting before it warns, once for each time. */
    private static final long BUSY_WARN_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** How often in a row the state row may change under a run before it gives up and waits. */
    private static final int LOST_IN_A_ROW = 10;

    private static final String CHANGE_MARKS = "UPDATE stage_pattern_state SET stages_upto = ?, builds_upto = ?"
            + " WHERE id = 1 AND generation = ? AND file_id = ? AND stages_upto = ? AND builds_upto = ?"
            // a file restored in place hands the ids under the marks out again, and its sequence says so
            + " AND COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'stages'), 0) >= ?"
            + " AND COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'builds'), 0) >= ?";
    private static final String OVER_CAP = " length(CAST(%s AS BLOB)) > " + GuardedPattern.MAX_NAME_BYTES;
    // each name read as the batch reads it, so a row it read can be told from one handed out again
    private static final String UNANSWERED_STAGES = "SELECT s.id, CASE WHEN" + String.format(OVER_CAP, "s.stage_name")
            + " THEN NULL ELSE s.stage_name END FROM stages s WHERE s.id > ? AND s.id <= ?"
            + " AND NOT EXISTS (SELECT 1 FROM stage_name_answers a WHERE a.name = s.stage_name)";
    private static final String UNANSWERED_BUILDS = "SELECT b.id, CASE WHEN" + String.format(OVER_CAP, "b.job_name")
            + " THEN NULL ELSE b.job_name END FROM builds b WHERE b.id > ? AND b.id <= ?"
            + " AND NOT EXISTS (SELECT 1 FROM job_name_answers a WHERE a.name = b.job_name)";

    private final MetricsStore store;
    /** Production Stage Pattern in use, or null while Count Deployments From a Production Stage is unchecked. */
    private volatile String pattern;
    /** Staged jobs and job names to sweep, at start, when the box is checked, and after a rename or a detach. */
    private volatile boolean sweep = true;
    /** Retention deleted rows, so names no row uses can go. */
    private volatile boolean prune;
    /** The executor runs go to, replaced when a stuck run is left behind. */
    private volatile ThreadPoolExecutor thread;
    private AtmostOneTaskExecutor<Void> runs;
    private ScheduledThreadPoolExecutor timer;
    /** Runs that failed in a row, for the wait before the next. */
    private int failures;
    /** When the first run the database kept waiting began, or 0 while it is not busy. */
    private long busySince;
    /** Whether that time was warned of. */
    private boolean busyWarned;
    /** When the name under test started, or 0 between tests, for the watchdog. */
    private volatile long nameSince;
    /** The pattern the watchdog found stuck on a name, or null. */
    private volatile String stuckPattern;

    /** For tests: the highest stage and build ids a run reads. */
    volatile long stagesLimit = Long.MAX_VALUE;
    volatile long buildsLimit = Long.MAX_VALUE;
    /** For tests: the most rows of each kind a batch reads. */
    volatile int batchSize = BATCH;
    /** For tests: how many names were tested. */
    final AtomicLong namesTested = new AtomicLong();
    /** For tests: how long one name may take before the watchdog finds the pattern stuck. */
    volatile long stuckNanos = STUCK_NANOS;
    /** For tests: how long the database may keep the check waiting before it warns. */
    volatile long busyWarnNanos = BUSY_WARN_NANOS;
    /** For tests: the stack size of the threads made for runs from now on, or 0 for the default. */
    static volatile long threadStackBytes;

    StageNameClassifier(MetricsStore store) {
        this.store = store;
    }

    /** The key the answers of {@code pattern} are stored under. */
    static String key(String pattern) {
        return RULES_VERSION + " " + pattern;
    }

    /**
     * Takes Production Stage Pattern as the settings hold it now, or null with the box unchecked,
     * and starts a run. A run resets the answers when the pattern is not the one they are for.
     * Checking the box sweeps the job names, for renames made while it was unchecked.
     */
    void use(String live) {
        synchronized (this) {
            String before = pattern;
            pattern = live;
            if (live == null) {
                return;
            }
            if (before == null) {
                sweep = true;
            }
            if (stuckPattern != null && !live.equals(stuckPattern)) {
                // the stuck thread is left behind; its commit fails on the reset this pattern makes
                if (thread != null) {
                    thread.shutdown();
                }
                thread = null;
                runs = null;
                stuckPattern = null;
            }
        }
        submit();
    }

    String pattern() {
        return pattern;
    }

    /** The pattern the watchdog found one name taking more than ten seconds on, or null. */
    String stuckPattern() {
        return stuckPattern;
    }

    /** Asks for the job names to be swept, after a rename or a detach changed rows. */
    void jobsRenamed() {
        sweep = true;
        submit();
    }

    /** Asks for the names no row uses any more to be pruned, after retention deleted rows. */
    void rowsDeleted() {
        prune = true;
        submit();
    }

    /** Starts a run unless one is queued already. Nothing while the box is unchecked. */
    Future<Void> submit() {
        if (pattern == null) {
            return CompletableFuture.completedFuture(null);
        }
        AtmostOneTaskExecutor<Void> next;
        synchronized (this) {
            if (runs == null) {
                ThreadPoolExecutor base = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                        daemon("Pipeline DORA Metrics stage names", threadStackBytes));
                thread = base;
                runs = new AtmostOneTaskExecutor<>(base, () -> run(base));
            }
            next = runs;
        }
        Runnable hook = store.beforeSubmit;
        if (hook != null) {
            hook.run();
        }
        try {
            return next.submit();
        } catch (RejectedExecutionException e) {
            // a stop shut this thread down after it was taken; the next trigger starts a new one
            LOGGER.log(Level.FINE, "Pipeline DORA Metrics: the stage name check stopped as a run was asked for", e);
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Stops: a run in progress ends at its next name, and this waits at most {@code waitMs} for
     * it. A later trigger starts a new thread.
     */
    void stop(long waitMs) {
        ThreadPoolExecutor base;
        ScheduledThreadPoolExecutor watch;
        synchronized (this) {
            base = thread;
            watch = timer;
            thread = null;
            runs = null;
            timer = null;
        }
        if (watch != null) {
            watch.shutdownNow();
        }
        if (base != null) {
            base.shutdown();
            try {
                if (!base.awaitTermination(waitMs, TimeUnit.MILLISECONDS)) {
                    LOGGER.fine("Pipeline DORA Metrics: the stage name check did not stop in time, leaving it behind");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Runs until every row has an answer for the pattern in use, or {@code timeoutMs} passed, for
     * tests and the timing harness.
     *
     * @return whether it caught up, false when a run did not end in time
     */
    boolean runNow(long timeoutMs) throws InterruptedException, ExecutionException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            try {
                submit().get(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                return false;
            }
            if (caughtUp()) {
                return true;
            }
            if (System.nanoTime() > deadline) {
                return false;
            }
        }
    }

    /** Whether the answers are for the pattern in use and no row up to the limits is past a mark. */
    boolean caughtUp() {
        String live = pattern;
        if (live == null || sweep || prune) {
            return live == null;
        }
        State state = store.read(StageNameClassifier::state);
        if (state == null || !key(live).equals(state.key)) {
            return false;
        }
        return store.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT EXISTS (SELECT 1 FROM stages WHERE id > ? AND id <= ?)"
                    + " OR EXISTS (SELECT 1 FROM builds WHERE id > ? AND id <= ?)")) {
                ps.setLong(1, state.stagesUpTo);
                ps.setLong(2, stagesLimit);
                ps.setLong(3, state.buildsUpTo);
                ps.setLong(4, buildsLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && !rs.getBoolean(1);
                }
            }
        });
    }

    private synchronized ScheduledThreadPoolExecutor timer() {
        if (timer == null) {
            timer = new ScheduledThreadPoolExecutor(1, daemon("Pipeline DORA Metrics stage names watchdog", 0));
            timer.setKeepAliveTime(10, TimeUnit.SECONDS);
            timer.allowCoreThreadTimeOut(true);
            timer.setRemoveOnCancelPolicy(true);
        }
        return timer;
    }

    private static ThreadFactory daemon(String name, long stackBytes) {
        return task -> {
            Thread t = new Thread(null, task, name, stackBytes);
            t.setDaemon(true);
            return t;
        };
    }

    private Void run(ThreadPoolExecutor base) {
        String live = pattern;
        if (live == null || thread != base) {
            return null;
        }
        long started = System.nanoTime();
        ScheduledFuture<?> watching = null;
        try {
            watching = timer().scheduleWithFixedDelay(() -> watch(live), 1, 1, TimeUnit.SECONDS);
            classify(base, live);
            failures = 0;
            if (busyWarned) {
                LOGGER.info("Pipeline DORA Metrics: the database is free again, so the check of the stage names against"
                        + " Production Stage Pattern goes on after " + TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - busySince)
                        + " s");
            }
            busySince = 0;
            busyWarned = false;
        } catch (SQLException | RuntimeException e) {
            long wait = Math.min(MAX_BACKOFF_MS, 1000L << Math.min(failures, 6));
            failures++;
            boolean busy = e instanceof SQLException && MetricsStore.isBusy((SQLException) e);
            LOGGER.log(failures == 1 && !busy ? Level.WARNING : Level.FINE, "Pipeline DORA Metrics: checking the stage"
                    + " names against Production Stage Pattern stopped, trying again in " + wait / 1000 + " s", e);
            if (busy) {
                warnIfBusyTooLong(started, e);
            }
            if (thread == base) {
                timer().schedule(() -> {
                    submit();
                }, wait, TimeUnit.MILLISECONDS);
            }
        } finally {
            if (watching != null) {
                watching.cancel(false);
            }
            nameSince = 0;
        }
        return null;
    }

    /** Warns once while the database keeps the check waiting for longer than a minute, with why. */
    private void warnIfBusyTooLong(long started, Exception e) {
        if (busySince == 0) {
            busySince = started;
        }
        long waited = System.nanoTime() - busySince;
        if (!busyWarned && waited > busyWarnNanos) {
            busyWarned = true;
            LOGGER.log(Level.WARNING, "Pipeline DORA Metrics: the database has kept the check of the stage names against"
                    + " Production Stage Pattern waiting for " + TimeUnit.NANOSECONDS.toSeconds(waited) + " s, so the stage"
                    + " mode figures stay pending until it is free. It still tries. " + e.getMessage(), e);
        }
    }

    private void watch(String live) {
        long since = nameSince;
        if (since != 0 && System.nanoTime() - since > stuckNanos && stuckPattern == null) {
            stuckPattern = live;
            LOGGER.warning("Pipeline DORA Metrics: Production Stage Pattern " + live + " has taken more than "
                    + TimeUnit.NANOSECONDS.toSeconds(STUCK_NANOS) + " seconds on one name, so the stage mode figures stay"
                    + " pending. Set a simpler pattern.");
        }
    }

    /** The state row: what the answers are for and how far they go. */
    static final class State {
        @SuppressWarnings("lgtm[jenkins/plaintext-storage]") // the pattern the answers are for, not a credential
        final String key;
        final long generation;
        final String fileId;
        final long stagesUpTo;
        final long buildsUpTo;

        State(String key, long generation, String fileId, long stagesUpTo, long buildsUpTo) {
            this.key = key;
            this.generation = generation;
            this.fileId = fileId;
            this.stagesUpTo = stagesUpTo;
            this.buildsUpTo = buildsUpTo;
        }
    }

    /** The state row, or null when there is none, as in a file an older version wrote. */
    static State state(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT pattern_key, generation, file_id, stages_upto, builds_upto"
                     + " FROM stage_pattern_state WHERE id = 1")) {
            return rs.next() ? new State(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getLong(4), rs.getLong(5)) : null;
        } catch (SQLException e) {
            if (MetricsStore.noSuchTable(e)) {
                return null;
            }
            throw e;
        }
    }

    private void classify(ThreadPoolExecutor base, String live) throws SQLException {
        GuardedPattern guarded = new GuardedPattern(live);
        String key = key(live);
        int lost = 0;
        while (thread == base && live.equals(pattern)) {
            State state = store.read(StageNameClassifier::state);
            if (state == null || !key.equals(state.key)) {
                reset(key);
                continue;
            }
            boolean committed;
            if (sweep) {
                sweep = false;
                boolean done = false;
                try {
                    sweepStagedJobs();
                    done = sweepJobNames(state, guarded, base);
                } finally {
                    if (!done) {
                        sweep = true;
                    }
                }
                committed = done;
            } else if (prune) {
                prune = false;
                boolean done = false;
                try {
                    done = prune(base);
                } finally {
                    if (!done) {
                        prune = true;
                    }
                }
                committed = done;
            } else {
                Batch batch = store.read(conn -> Batch.read(conn, state, batchSize, stagesLimit, buildsLimit));
                if (batch.isEmpty()) {
                    return;
                }
                if (!batch.decide(this, guarded, base)) {
                    return;
                }
                committed = commit(state, batch);
            }
            if (thread != base) {
                return;
            }
            if (committed) {
                lost = 0;
            } else if (++lost >= LOST_IN_A_ROW) {
                throw new SQLException("the stage name answers kept changing under the check");
            }
        }
    }

    /** Tests one name, with the watchdog watching. A name over the length cap never matches and is not tested. */
    boolean test(GuardedPattern guarded, String name) {
        if (GuardedPattern.tooLong(name)) {
            return false;
        }
        nameSince = System.nanoTime();
        try {
            Runnable hook = store.beforeNameTest;
            if (hook != null) {
                hook.run();
            }
            namesTested.incrementAndGet();
            return guarded.test(name) == GuardedPattern.Answer.MATCH;
        } finally {
            nameSince = 0;
        }
    }

    /** Starts the answers again for {@code key}: no answer, both marks at 0, the generation raised. */
    private void reset(String key) throws SQLException {
        store.write(conn -> {
            conn.setAutoCommit(false);
            MetricsStore.createStageTables(conn);
            State now = state(conn);
            if (now != null && key.equals(now.key)) {
                conn.commit();
                return null;
            }
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM stage_name_answers");
                stmt.executeUpdate("DELETE FROM stage_name_matches");
                stmt.executeUpdate("DELETE FROM job_name_answers");
                stmt.executeUpdate("DELETE FROM job_name_matches");
            }
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO stage_pattern_state"
                    + " (id, pattern_key, generation, file_id, stages_upto, builds_upto) VALUES (1, ?, 1, ?, 0, 0)"
                    + " ON CONFLICT(id) DO UPDATE SET pattern_key = excluded.pattern_key, generation = generation + 1,"
                    + " stages_upto = 0, builds_upto = 0")) {
                ps.setString(1, key);
                ps.setString(2, UUID.randomUUID().toString());
                ps.executeUpdate();
            }
            conn.commit();
            return null;
        }, true);
    }

    /** Adds the jobs with a stage row and no staged_jobs row, as rows an older version recorded. */
    private void sweepStagedJobs() throws SQLException {
        long limit = buildsLimit;
        List<String> names = new ArrayList<>();
        boolean[] overCap = new boolean[1];
        store.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT CASE WHEN" + String.format(OVER_CAP, "b.job_name")
                    + " THEN NULL ELSE b.job_name END FROM builds b WHERE b.id <= ?"
                    + " AND NOT EXISTS (SELECT 1 FROM staged_jobs j WHERE j.name = b.job_name)"
                    + " AND EXISTS (SELECT 1 FROM stages s WHERE s.build_id = b.id)")) {
                ps.setLong(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        if (name == null) {
                            overCap[0] = true;
                        } else {
                            names.add(name);
                        }
                    }
                }
            }
            return null;
        });
        if (names.isEmpty() && !overCap[0]) {
            return;
        }
        store.write(conn -> {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO staged_jobs (name) VALUES (?)")) {
                for (String name : names) {
                    ps.setString(1, name);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            if (overCap[0]) {
                try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO staged_jobs (name)"
                        + " SELECT DISTINCT b.job_name FROM builds b WHERE b.id <= ? AND" + String.format(OVER_CAP, "b.job_name")
                        + " AND EXISTS (SELECT 1 FROM stages s WHERE s.build_id = b.id)")) {
                    ps.setLong(1, limit);
                    ps.executeUpdate();
                }
            }
            conn.commit();
            return null;
        }, true);
    }

    /**
     * Decides every job name with no answer, as after a rename. False when the state row changed
     * meanwhile, and then it is done again.
     */
    private boolean sweepJobNames(State state, GuardedPattern guarded, ThreadPoolExecutor base) throws SQLException {
        long limit = buildsLimit;
        Batch batch = new Batch();
        store.read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT CASE WHEN" + String.format(OVER_CAP, "b.job_name")
                    + " THEN NULL ELSE b.job_name END FROM builds b WHERE b.id <= ?"
                    + " AND NOT EXISTS (SELECT 1 FROM job_name_answers a WHERE a.name = b.job_name)")) {
                ps.setLong(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String name = rs.getString(1);
                        if (name == null) {
                            batch.jobsOverCapFrom = 0;
                            batch.jobsOverCapUpTo = limit;
                        } else {
                            batch.jobs.add(new Row(0, name, -1));
                        }
                    }
                }
            }
            return null;
        });
        batch.stagesUpTo = state.stagesUpTo;
        batch.buildsUpTo = state.buildsUpTo;
        if (batch.jobs.isEmpty() && batch.jobsOverCapUpTo == batch.jobsOverCapFrom) {
            return true;
        }
        for (Row row : batch.jobs) {
            if (thread != base) {
                return false;
            }
            batch.jobAnswers.put(row.name, test(guarded, row.name));
        }
        return commit(state, batch);
    }

    /**
     * Deletes the answers no row uses any more: a stage name whose newest row under the mark is
     * older than the oldest stage row kept, and a job name no build has. Each stage row under
     * the mark has an answer whose last row is that row or a newer one, so a name a kept row
     * uses stays. A staged job that was detached and whose builds are all gone goes too, since no
     * build is recorded under that name again. False when it stopped first.
     */
    private boolean prune(ThreadPoolExecutor base) throws SQLException {
        String unused = " (SELECT name FROM stage_name_answers WHERE last_id < (SELECT COALESCE(MIN(id), "
                + Long.MAX_VALUE + ") FROM stages) ORDER BY last_id LIMIT " + PRUNE_CHUNK + ")";
        while (true) {
            if (thread != base) {
                return false;
            }
            int deleted = store.write(conn -> {
                conn.setAutoCommit(false);
                int gone;
                try (Statement stmt = conn.createStatement()) {
                    stmt.executeUpdate("DELETE FROM stage_name_matches WHERE name IN" + unused);
                    gone = stmt.executeUpdate("DELETE FROM stage_name_answers WHERE name IN" + unused);
                }
                conn.commit();
                return gone;
            }, true);
            if (deleted < PRUNE_CHUNK) {
                break;
            }
        }
        store.write(conn -> {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("DELETE FROM job_name_matches WHERE NOT EXISTS"
                        + " (SELECT 1 FROM builds b WHERE b.job_name = job_name_matches.name)");
                stmt.executeUpdate("DELETE FROM job_name_answers WHERE NOT EXISTS"
                        + " (SELECT 1 FROM builds b WHERE b.job_name = job_name_answers.name)");
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM staged_jobs WHERE name GLOB ?"
                    + " AND NOT EXISTS (SELECT 1 FROM builds b WHERE b.job_name = staged_jobs.name)")) {
                ps.setString(1, "*" + MetricsStore.DELETED_MARKER + "[0-9]*");
                ps.executeUpdate();
            }
            conn.commit();
            return null;
        }, true);
        return true;
    }

    /**
     * Writes the answers of {@code batch} with its marks, if the state row is still the one the
     * batch was read under and no row it did not read came in under its marks. False, and nothing
     * written, when either is not so.
     */
    private boolean commit(State state, Batch batch) throws SQLException {
        return store.write(conn -> {
            Runnable hook = store.beforeAnswersCommit;
            if (hook != null) {
                hook.run();
            }
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(CHANGE_MARKS)) {
                ps.setLong(1, batch.stagesUpTo);
                ps.setLong(2, batch.buildsUpTo);
                ps.setLong(3, state.generation);
                ps.setString(4, state.fileId);
                ps.setLong(5, state.stagesUpTo);
                ps.setLong(6, state.buildsUpTo);
                ps.setLong(7, batch.stagesUpTo);
                ps.setLong(8, batch.buildsUpTo);
                if (ps.executeUpdate() != 1) {
                    conn.rollback();
                    return false;
                }
            }
            try (PreparedStatement answer = conn.prepareStatement("INSERT INTO stage_name_answers (name, matches, last_id)"
                    + " VALUES (?, ?, ?) ON CONFLICT(name) DO UPDATE SET last_id = max(last_id, excluded.last_id)");
                 PreparedStatement match = conn.prepareStatement("INSERT OR IGNORE INTO stage_name_matches (name) VALUES (?)")) {
                for (Map.Entry<String, long[]> e : batch.stageAnswers.entrySet()) {
                    answer.setString(1, e.getKey());
                    answer.setLong(2, e.getValue()[0]);
                    answer.setLong(3, e.getValue()[1]);
                    answer.addBatch();
                    if (e.getValue()[0] == 1) {
                        match.setString(1, e.getKey());
                        match.addBatch();
                    }
                }
                answer.executeBatch();
                match.executeBatch();
            }
            if (batch.stagesOverCap) {
                // a name over the cap never enters the JVM, and never matches
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO stage_name_answers (name, matches, last_id)"
                        + " SELECT stage_name, 0, MAX(id) FROM stages WHERE id > ? AND id <= ? AND"
                        + String.format(OVER_CAP, "stage_name") + " GROUP BY stage_name"
                        + " ON CONFLICT(name) DO UPDATE SET last_id = max(last_id, excluded.last_id)")) {
                    ps.setLong(1, state.stagesUpTo);
                    ps.setLong(2, batch.stagesUpTo);
                    ps.executeUpdate();
                }
            }
            try (PreparedStatement answer = conn.prepareStatement("INSERT OR IGNORE INTO job_name_answers (name, matches) VALUES (?, ?)");
                 PreparedStatement match = conn.prepareStatement("INSERT OR IGNORE INTO job_name_matches (name) VALUES (?)")) {
                for (Map.Entry<String, Boolean> e : batch.jobAnswers.entrySet()) {
                    answer.setString(1, e.getKey());
                    answer.setInt(2, e.getValue() ? 1 : 0);
                    answer.addBatch();
                    if (e.getValue()) {
                        match.setString(1, e.getKey());
                        match.addBatch();
                    }
                }
                answer.executeBatch();
                match.executeBatch();
            }
            if (batch.jobsOverCapUpTo > batch.jobsOverCapFrom) {
                try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO job_name_answers (name, matches)"
                        + " SELECT DISTINCT job_name, 0 FROM builds WHERE id > ? AND id <= ? AND"
                        + String.format(OVER_CAP, "job_name"))) {
                    ps.setLong(1, batch.jobsOverCapFrom);
                    ps.setLong(2, batch.jobsOverCapUpTo);
                    ps.executeUpdate();
                }
            }
            if (batch.stagesUpTo > state.stagesUpTo) {
                // the recorder adds these as it stores them; rows an older version stored get them here
                try (PreparedStatement ps = conn.prepareStatement("INSERT OR IGNORE INTO staged_jobs (name)"
                        + " SELECT DISTINCT b.job_name FROM stages s JOIN builds b ON b.id = s.build_id"
                        + " WHERE s.id > ? AND s.id <= ?")) {
                    ps.setLong(1, state.stagesUpTo);
                    ps.setLong(2, batch.stagesUpTo);
                    ps.executeUpdate();
                }
            }
            if (unreadAndUnanswered(conn, UNANSWERED_STAGES, state.stagesUpTo, batch.stagesUpTo, batch.stages)
                    || unreadAndUnanswered(conn, UNANSWERED_BUILDS, state.buildsUpTo, batch.buildsUpTo, batch.builds)) {
                conn.rollback();
                return false;
            }
            conn.commit();
            return true;
        }, true);
    }

    /**
     * Whether a row from {@code from} to {@code to} has a name without an answer, once the batch's
     * answers went in, and is not a row the batch read with the same name. Only a file restored
     * under the run puts such a row there, on an id it hands out again with marks and sequences as
     * they were, under any name. A row the batch read with that name is no sign: its answer is kept
     * under the name as Java reads it, which differs from the row's for a name another tool wrote
     * that is not valid UTF-8, and the name reads the same way both times.
     */
    private static boolean unreadAndUnanswered(Connection conn, String sql, long from, long to, List<Row> read)
            throws SQLException {
        if (to <= from) {
            return false;
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, from);
            ps.setLong(2, to);
            try (ResultSet rs = ps.executeQuery()) {
                java.util.Map<Long, String> names = null;
                while (rs.next()) {
                    if (names == null) {
                        names = new java.util.HashMap<>();
                        for (Row row : read) {
                            names.put(row.id, row.name);
                        }
                    }
                    long id = rs.getLong(1);
                    if (!names.containsKey(id) || !java.util.Objects.equals(names.get(id), rs.getString(2))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** A row past a mark: its id, its name or null when over the byte cap, and the name's answer or -1. */
    static final class Row {
        final long id;
        final String name;
        final int answer;

        Row(long id, String name, int answer) {
            this.id = id;
            this.name = name;
            this.answer = answer;
        }
    }

    /** The rows past the marks one run reads at once, and what it decided for them. */
    static final class Batch {
        final List<Row> builds = new ArrayList<>();
        final List<Row> stages = new ArrayList<>();
        /** Job names without a row in this batch: the job sweep. */
        final List<Row> jobs = new ArrayList<>();
        /** The new marks. */
        long stagesUpTo;
        long buildsUpTo;
        /** Each stage name decided, as {@code [matches, newest row id]}. */
        final Map<String, long[]> stageAnswers = new LinkedHashMap<>();
        /** Each job name tested here. */
        final Map<String, Boolean> jobAnswers = new LinkedHashMap<>();
        boolean stagesOverCap;
        /** The job names over the cap in the build rows after the first and up to the second are written by SQL. */
        long jobsOverCapFrom;
        long jobsOverCapUpTo;

        boolean isEmpty() {
            return builds.isEmpty() && stages.isEmpty();
        }

        static Batch read(Connection conn, State state, int size, long stagesLimit, long buildsLimit) throws SQLException {
            Batch batch = new Batch();
            batch.stagesUpTo = state.stagesUpTo;
            batch.buildsUpTo = state.buildsUpTo;
            rows(conn, "SELECT b.id, CASE WHEN" + String.format(OVER_CAP, "b.job_name") + " THEN NULL ELSE b.job_name END,"
                    + " a.matches FROM builds b LEFT JOIN job_name_answers a ON a.name = b.job_name"
                    + " WHERE b.id > ? AND b.id <= ? ORDER BY b.id LIMIT ?", state.buildsUpTo, buildsLimit, size, batch.builds);
            rows(conn, "SELECT s.id, CASE WHEN" + String.format(OVER_CAP, "s.stage_name") + " THEN NULL ELSE s.stage_name END,"
                    + " a.matches FROM stages s LEFT JOIN stage_name_answers a ON a.name = s.stage_name"
                    + " WHERE s.id > ? AND s.id <= ? ORDER BY s.id LIMIT ?", state.stagesUpTo, stagesLimit, size, batch.stages);
            return batch;
        }

        private static void rows(Connection conn, String sql, long after, long limit, int size, List<Row> rows)
                throws SQLException {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, after);
                ps.setLong(2, limit);
                ps.setInt(3, size);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        int answer = rs.getInt(3);
                        if (rs.wasNull()) {
                            answer = -1;
                        }
                        rows.add(new Row(rs.getLong(1), rs.getString(2), answer));
                    }
                }
            }
        }

        /**
         * Decides the name of each row in id order, testing the ones without an answer, and moves
         * the marks to the last row decided. Testing stops after {@link #MATCHING_NANOS} for each
         * kind, so a batch of costly names still commits often. False when the run was left
         * behind meanwhile.
         */
        boolean decide(StageNameClassifier classifier, GuardedPattern guarded, ThreadPoolExecutor base) {
            long spent = 0;
            long from = buildsUpTo;
            boolean jobsOverCap = false;
            for (Row row : builds) {
                if (row.name == null) {
                    jobsOverCap = true;
                } else if (row.answer < 0 && !jobAnswers.containsKey(row.name)) {
                    if (spent > MATCHING_NANOS) {
                        break;
                    }
                    if (classifier.thread != base) {
                        return false;
                    }
                    long start = System.nanoTime();
                    jobAnswers.put(row.name, classifier.test(guarded, row.name));
                    spent += System.nanoTime() - start;
                }
                buildsUpTo = row.id;
            }
            spent = 0;
            Map<String, Boolean> tested = new LinkedHashMap<>();
            for (Row row : stages) {
                if (row.name == null) {
                    stagesOverCap = true;
                } else {
                    long matches;
                    if (row.answer >= 0) {
                        matches = row.answer;
                    } else {
                        Boolean known = tested.get(row.name);
                        if (known == null) {
                            if (spent > MATCHING_NANOS) {
                                break;
                            }
                            if (classifier.thread != base) {
                                return false;
                            }
                            long start = System.nanoTime();
                            known = classifier.test(guarded, row.name);
                            spent += System.nanoTime() - start;
                            tested.put(row.name, known);
                        }
                        matches = known ? 1 : 0;
                    }
                    long[] answer = stageAnswers.get(row.name);
                    if (answer == null) {
                        stageAnswers.put(row.name, new long[] {matches, row.id});
                    } else {
                        answer[1] = row.id;
                    }
                }
                stagesUpTo = row.id;
            }
            if (jobsOverCap) {
                jobsOverCapFrom = from;
                jobsOverCapUpTo = buildsUpTo;
            }
            return true;
        }
    }
}
