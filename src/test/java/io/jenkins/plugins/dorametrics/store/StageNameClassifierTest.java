package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The background check that decides once whether Production Stage Pattern matches each stage name
 * and job name: what starts it, what it writes, and how it recovers.
 */
class StageNameClassifierTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final String PATTERN = "(?i).*deploy.*prod.*";
    /** A pattern that reads millions of characters of a long name made of its words. */
    private static final String UP_TO_FOUR = "(?i)(?:.*deploy){1,4}.*prod.*";
    private static final JobScope ALL = JobScope.excluding(Set.of());

    @TempDir
    Path dir;

    private final long now = System.currentTimeMillis();

    /** The stores this test opened. */
    private final List<MetricsStore> opened = new ArrayList<>();

    private MetricsStore store(String file) {
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + dir.resolve(file));
        opened.add(store);
        return store;
    }

    /**
     * Stops the check of every store this test opened, passed or failed. A retry left scheduled
     * would run once the folder is gone and log its failure into the next test.
     */
    @AfterEach
    void stopTheChecks() {
        for (MetricsStore store : opened) {
            store.classifier.stop(5000);
            store.close();
        }
    }

    /** The deployments of the last day as they are now, with the builds not checked yet when there are any. */
    private String read(MetricsStore store, String pattern) {
        long[] counts = store.countStageDeployments(now - DAY, now, ".*", ALL, null, pattern);
        return "successful " + counts[MetricsStore.SUCCESSFUL_DEPLOYMENTS] + ", all " + counts[MetricsStore.DEPLOYMENTS]
                + (counts[MetricsStore.PENDING_BUILDS] > 0 ? ", pending " + counts[MetricsStore.PENDING_BUILDS] : "");
    }

    /** As above, once every name is checked against {@code pattern}. */
    private String counts(MetricsStore store, String pattern) {
        ProbeBuilds.classifyNow(store, pattern);
        return read(store, pattern);
    }

    /** Each build of the last day that deployed or is not checked yet, as job#number=result. */
    private static String deployments(MetricsStore store, long from, long to, String pattern) {
        List<String> found = new ArrayList<>();
        for (MetricsStore.BuildRecord b : store.stageDeployments(null, from, to, ALL, pattern)) {
            found.add(b.jobName.replace("\u0000", "\\0").replaceAll("x{20,}", "x...") + "#" + b.buildNumber + "=" + b.result);
        }
        found.sort(null);
        return String.join(" ", found);
    }

    private long count(Path file, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private void execute(Path file, String... sql) throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            for (String s : sql) {
                st.executeUpdate(s);
            }
        }
    }

    /** Waits up to 20 seconds for the check to catch up by itself, with nothing else starting it. */
    private static boolean caughtUpBySelf(MetricsStore store) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (store.classifier.caughtUp()) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }

    /** A hook that holds the first name test until {@code release} opens, and says when it is held. */
    private static Runnable holdFirst(CountDownLatch held, CountDownLatch release) {
        AtomicBoolean first = new AtomicBoolean(true);
        return () -> {
            if (first.compareAndSet(true, false)) {
                held.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    // === what it writes ===

    @Test
    void aNameOverTheCapIsDecidedAsNoMatchAndNeverLeftPending() throws Exception {
        Path file = dir.resolve("cap.db");
        MetricsStore store = store("cap.db");
        List<MetricsStore.StageRow> rows = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            // SQL length() stops at the NUL, so it says these are 16 characters long
            rows.add(new MetricsStore.StageRow("Deploy to prod " + i + "\u0000" + "x".repeat(20_000), 1000, "SUCCESS"));
        }
        rows.add(new MetricsStore.StageRow("Deploy to production", 1000, "SUCCESS"));
        store.recordBuild("nul", 1, now - 2 * HOUR, 30_000, "SUCCESS", "SCM", null, rows, List.of());
        ProbeBuilds.build(store, "nul", 2, now - 2 * HOUR + 1, "SUCCESS", "Deploy to prod 0\u0000" + "x".repeat(20_000) + "=SUCCESS");
        assertEquals("20 20018", count(file, "SELECT MAX(length(stage_name)) FROM stages") + " "
                + count(file, "SELECT MAX(length(CAST(stage_name AS BLOB))) FROM stages"), "what SQL length() and the bytes say");
        // 300 bytes, under the byte cap, and 300 characters, over the cap Java tests names against
        ProbeBuilds.build(store, "wide", 1, now - 2 * HOUR + 2, "SUCCESS", "Deploy to prod ".repeat(20) + "=SUCCESS");
        ProbeBuilds.build(store, "deploy-prod\u0000" + "x".repeat(20_000), 1, now - 2 * HOUR + 3, "SUCCESS");

        // while the check is held on its first name, the build of the job over the cap is decided already
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.beforeNameTest = holdFirst(held, release);
        try {
            store.useStagePattern(PATTERN);
            assertTrue(held.await(60, TimeUnit.SECONDS));
            assertEquals("nul#1=PENDING nul#2=PENDING wide#1=PENDING", deployments(store, now - DAY, now, PATTERN),
                    "the job over the cap never matches, so its build is not pending");
        } finally {
            release.countDown();
        }
        assertEquals("successful 1, all 1", counts(store, PATTERN), "and nothing is left pending");
        assertEquals("nul#1=SUCCESS", deployments(store, now - DAY, now, PATTERN));
        assertEquals(3, store.classifier.namesTested.get(),
                "Deploy to production and the job names nul and wide: the 300 characters are over the length cap, and no name"
                + " over the byte cap is read into Java");
        assertEquals(20, count(file, "SELECT COUNT(*) FROM stage_name_answers WHERE matches = 0"
                + " AND length(CAST(name AS BLOB)) > 1024"), "each stage name over the cap has its answer");
        assertEquals(1, count(file, "SELECT COUNT(*) FROM job_name_answers WHERE matches = 0"
                + " AND length(CAST(name AS BLOB)) > 1024"), "and so has the job name");
        assertEquals(List.of("Deploy to production"), store.checkStageNames(PATTERN).names);
        store.close();
    }

    @Test
    void aNameTheTestGivesUpOnGetsTheSameAnswerIdleUnderLoadAndInAFreshStore() throws Exception {
        // the first reads about 11 million characters before it matches, the second fewer than a million
        String givenUp = "deploy prod" + " deploy".repeat(35);
        String matched = "deploy prod" + " deploy".repeat(20);
        MetricsStore writer = store("load.db");
        ProbeBuilds.build(writer, "slow", 1, now - HOUR, "SUCCESS", givenUp + "=SUCCESS");
        ProbeBuilds.build(writer, "quick", 1, now - HOUR + 1, "SUCCESS", matched + "=SUCCESS");
        writer.close();
        assertTrue(java.util.regex.Pattern.compile(UP_TO_FOUR).matcher(givenUp).matches(), "the pattern matches it, given time");

        List<String> answers = new ArrayList<>();
        answers.add("cold " + afresh(store("load.db")));
        MetricsStore loaded = store("load.db");
        answers.add("under load " + underLoad(() -> afresh(loaded)));
        answers.add("the check under load " + underLoad(() -> store("load.db").checkStageNames(UP_TO_FOUR).names));
        answers.add("after the load " + afresh(loaded));
        answers.add("fresh " + afresh(store("load.db")));
        assertEquals("[cold successful 1, all 1, under load successful 1, all 1, the check under load [" + matched
                + "], after the load successful 1, all 1, fresh successful 1, all 1]", answers.toString());
    }

    /** Every name checked again from nothing, then the count. */
    private String afresh(MetricsStore store) {
        ProbeBuilds.classifyNow(store, "(?!)");
        return counts(store, UP_TO_FOUR);
    }

    /** Busy threads, three for each processor, until {@code body} ends. */
    private static <T> T underLoad(java.util.concurrent.Callable<T> body) throws Exception {
        AtomicBoolean spin = new AtomicBoolean(true);
        List<Thread> load = new ArrayList<>();
        for (int i = 0; i < Runtime.getRuntime().availableProcessors() * 3; i++) {
            Thread busy = new Thread(() -> {
                long x = 0;
                while (spin.get()) {
                    x += System.nanoTime() % 7;
                }
                if (x == 42) {
                    System.out.print("");
                }
            });
            busy.setDaemon(true);
            busy.start();
            load.add(busy);
        }
        try {
            return body.call();
        } finally {
            spin.set(false);
            for (Thread busy : load) {
                busy.join();
            }
        }
    }

    @Test
    void aStageNameAnsweredBeforeKeepsItsNewestRowSoPruningKeepsItWhileARowUsesIt() throws Exception {
        MetricsStore store = store("lastid.db");
        ProbeBuilds.build(store, "app", 1, now - 40 * DAY, "SUCCESS", "Deploy to production-eu=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        // a later run finds the name answered, and its newest row is now this build's
        ProbeBuilds.build(store, "app", 2, now - HOUR, "SUCCESS", "Deploy to production-us=SUCCESS",
                "Deploy to production-eu=FAILURE");
        assertEquals("successful 0, all 1", counts(store, PATTERN), "eu never passed, so the deployment failed");
        store.cleanup(now - 30 * DAY);
        assertEquals("successful 0, all 1", counts(store, PATTERN), "and still does once build 1 is gone");
        assertEquals(2, count(dir.resolve("lastid.db"), "SELECT COUNT(*) FROM stage_name_matches"), "both names are kept");
        store.close();
    }

    @Test
    void retentionPrunesTheAnswersNoKeptRowUsesOnTheCheckThreadBetweenBatches() throws Exception {
        Path file = dir.resolve("prune.db");
        MetricsStore store = store("prune.db");
        ProbeBuilds.build(store, "old", 1, now - 40 * DAY, "SUCCESS", "Deploy to production-old=SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS", "Build=SUCCESS");
        assertEquals("successful 1, all 1", counts(store, PATTERN));
        assertEquals(3, count(file, "SELECT COUNT(*) FROM stage_name_answers"));
        assertEquals(2, count(file, "SELECT COUNT(*) FROM job_name_answers"));

        // the check is held on a new name while retention runs
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.beforeNameTest = holdFirst(held, release);
        try {
            ProbeBuilds.build(store, "app", 2, now - HOUR / 2, "SUCCESS", "Deploy to production-new=SUCCESS");
            assertTrue(held.await(60, TimeUnit.SECONDS));
            store.cleanup(now - 30 * DAY);
            assertEquals(3, count(file, "SELECT COUNT(*) FROM stage_name_answers"), "nothing is pruned while a batch is open");
        } finally {
            release.countDown();
        }
        assertEquals("successful 2, all 2", counts(store, PATTERN));
        assertEquals(List.of("Build", "Deploy to production", "Deploy to production-new"), names(file, "stage_name_answers"),
                "the name only the deleted build had is gone");
        assertEquals(List.of("app"), names(file, "job_name_answers"));
        assertEquals(List.of("Deploy to production", "Deploy to production-new"), names(file, "stage_name_matches"));
        store.close();
    }

    private static List<String> names(Path file, String table) throws Exception {
        List<String> names = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM " + table + " ORDER BY name")) {
            while (rs.next()) {
                names.add(rs.getString(1));
            }
        }
        return names;
    }

    @Test
    void aJobThatRecordedAStageStaysOneWhenRetentionDeletesThatBuild() throws Exception {
        MetricsStore store = store("staged.db");
        ProbeBuilds.build(store, "old-deploy-prod", 1, now - 40 * DAY, "SUCCESS", "Build=SUCCESS");
        // a Jenkinsfile that did not compile: FAILURE and not one stage row
        ProbeBuilds.build(store, "old-deploy-prod", 2, now - HOUR, "FAILURE");
        assertEquals("successful 0, all 0", counts(store, PATTERN), "a Pipeline job never counts by its name");
        store.cleanup(now - 30 * DAY);
        assertEquals(0, count(dir.resolve("staged.db"), "SELECT COUNT(*) FROM stages"));
        assertEquals("successful 0, all 0", counts(store, PATTERN), "nor once its only staged build is gone");
        store.close();
    }

    @Test
    void aFileWrittenOverInPlaceIsReadAfresh() throws Exception {
        Path live = dir.resolve("live.db");
        Path backup = dir.resolve("backup.db");
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + live);
        for (int i = 1; i <= 3; i++) {
            ProbeBuilds.build(store, "app", i, now - 10 * HOUR + i, "SUCCESS", "Build=SUCCESS");
        }
        ProbeBuilds.build(store, "tool", 1, now - 10 * HOUR, "SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        MetricsStore other = new MetricsStore("jdbc:sqlite:" + backup);
        ProbeBuilds.build(other, "app", 1, now - 5 * HOUR, "SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(other, "app", 2, now - 4 * HOUR, "SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(other, "app", 3, now - 3 * HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(other, "app", 4, now - 2 * HOUR, "SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(other, "deploy-prod", 1, now - 2 * HOUR, "SUCCESS");
        assertEquals("successful 2, all 2", counts(other, PATTERN));
        other.close();
        store.close();
        // a copy written over the file, so it keeps its identity on the file system
        byte[] bytes = Files.readAllBytes(backup);
        try (FileChannel channel = FileChannel.open(live, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            channel.write(ByteBuffer.wrap(bytes));
        }
        Files.deleteIfExists(dir.resolve("live.db-wal"));
        Files.deleteIfExists(dir.resolve("live.db-shm"));
        assertEquals("successful 2, all 2", counts(store, PATTERN), "the names of the file there now");
        assertEquals("successful 2, all 2", read(new MetricsStore("jdbc:sqlite:" + live), PATTERN), "as a fresh store reads it");
    }

    @Test
    void aFileRestoredInPlaceUnderARunIsNotTakenAsChecked() throws Exception {
        Path file = dir.resolve("restored.db");
        MetricsStore store = store("restored.db");
        ProbeBuilds.build(store, "app", 1, now - 5 * HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        long stages = count(file, "SELECT MAX(id) FROM stages");
        long builds = count(file, "SELECT MAX(id) FROM builds");
        // unchecked, so the two builds start no run that answers them before the hook below is in place
        store.useStagePattern(null);
        ProbeBuilds.build(store, "app", 2, now - 4 * HOUR, "SUCCESS", "Smoke test=SUCCESS");
        ProbeBuilds.build(store, "app", 3, now - 3 * HOUR, "SUCCESS", "Build=SUCCESS");
        // as the run commits, the file goes back to a copy taken when the marks were where they are,
        // so its ids after them are handed out again
        AtomicBoolean once = new AtomicBoolean(true);
        store.beforeAnswersCommit = () -> {
            if (once.compareAndSet(true, false)) {
                try {
                    execute(file, "DELETE FROM stages WHERE id > " + stages, "DELETE FROM builds WHERE id > " + builds,
                            "UPDATE sqlite_sequence SET seq = " + stages + " WHERE name = 'stages'",
                            "UPDATE sqlite_sequence SET seq = " + builds + " WHERE name = 'builds'");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        assertFalse(once.get(), "the file was restored under the run");
        store.beforeAnswersCommit = null;
        long reused = ProbeBuilds.build(store, "app", 2, now - 2 * HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        assertEquals(builds + 1, reused, "the id is handed out again");
        assertEquals("successful 1, all 1", counts(store, PATTERN), "the build on the id handed out again is checked");
        store.close();
    }

    @Test
    void aFileRestoredUnderARunWithTheSameMarksAndSequenceIsNotTakenAsChecked() throws Exception {
        Path file = dir.resolve("same.db");
        MetricsStore store = store("same.db");
        ProbeBuilds.build(store, "app", 1, now - 5 * HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        store.useStagePattern(null);
        ProbeBuilds.build(store, "app", 2, now - 4 * HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "app", 3, now - 3 * HOUR, "SUCCESS", "Build=SUCCESS");
        long deployRow = count(file, "SELECT s.id FROM stages s JOIN builds b ON b.id = s.build_id WHERE b.build_number = 2");
        long build2 = count(file, "SELECT id FROM builds WHERE build_number = 2");
        long sequence = count(file, "SELECT seq FROM sqlite_sequence WHERE name = 'stages'");
        // a copy is taken here, then app#2 is recorded again, which gives its stage a row past the sequence
        ProbeBuilds.build(store, "app", 2, now - 4 * HOUR, "SUCCESS", "Build=SUCCESS");
        long newRow = count(file, "SELECT MAX(id) FROM stages");
        store.classifier.batchSize = 1;
        AtomicBoolean once = new AtomicBoolean(true);
        store.beforeAnswersCommit = () -> {
            if (once.compareAndSet(true, false)) {
                try {
                    // the copy back in place under the run, with the same state row, so marks and sequence agree
                    execute(file, "DELETE FROM stages WHERE id = " + newRow,
                            "INSERT INTO stages (id, build_id, stage_name, duration_ms, result) VALUES (" + deployRow + ", "
                                    + build2 + ", 'Deploy to production', 5000, 'SUCCESS')",
                            "UPDATE sqlite_sequence SET seq = " + sequence + " WHERE name = 'stages'");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        String after;
        try {
            after = counts(store, PATTERN);
        } finally {
            store.beforeAnswersCommit = null;
            store.classifier.batchSize = StageNameClassifier.BATCH;
        }
        assertFalse(once.get(), "the copy went back under the run");
        assertEquals("successful 1, all 1", after, "the deployment on the restored row is checked, not taken as checked");
        store.close();
    }

    @Test
    void aFileRestoredUnderARunThatHandsOutAgainAnIdTheRunReadIsNotTakenAsChecked() throws Exception {
        Path file = dir.resolve("reuse.db");
        MetricsStore store = store("reuse.db");
        ProbeBuilds.build(store, "app", 1, now - 5 * HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        long stages = count(file, "SELECT MAX(id) FROM stages");
        long builds = count(file, "SELECT MAX(id) FROM builds");
        // a copy is taken here, then app#2 is recorded and the run reads its rows one at a time
        store.useStagePattern(null);
        ProbeBuilds.build(store, "app", 2, now - 4 * HOUR, "SUCCESS", "Build=SUCCESS");
        long readStage = count(file, "SELECT MAX(id) FROM stages");
        long readBuild = count(file, "SELECT MAX(id) FROM builds");
        store.classifier.batchSize = 1;
        AtomicBoolean once = new AtomicBoolean(true);
        store.beforeAnswersCommit = () -> {
            if (once.compareAndSet(true, false)) {
                try {
                    // the copy back in place under the run, then a build recorded on it takes the ids the run read
                    execute(file, "DELETE FROM stages WHERE id = " + readStage, "DELETE FROM builds WHERE id = " + readBuild,
                            "UPDATE sqlite_sequence SET seq = " + stages + " WHERE name = 'stages'",
                            "UPDATE sqlite_sequence SET seq = " + builds + " WHERE name = 'builds'",
                            "INSERT INTO builds (job_name, build_number, timestamp, duration_ms, result, trigger_type) VALUES ('app', 9, "
                                    + (now - 2 * HOUR) + ", 1000, 'SUCCESS', 'SCM')",
                            "INSERT INTO stages (build_id, stage_name, duration_ms, result) VALUES ((SELECT MAX(id) FROM builds),"
                                    + " 'Deploy to production', 5000, 'SUCCESS')");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        String after;
        try {
            after = counts(store, PATTERN);
        } finally {
            store.beforeAnswersCommit = null;
            store.classifier.batchSize = StageNameClassifier.BATCH;
        }
        assertFalse(once.get(), "the copy went back under the run");
        assertEquals(readStage, count(file, "SELECT s.id FROM stages s WHERE s.stage_name = 'Deploy to production'"),
                "the new stage row has the id the run read");
        assertEquals(readBuild, count(file, "SELECT id FROM builds WHERE build_number = 9"), "the new build has the id the run read");
        assertEquals("successful 1, all 1", after, "the deployment on an id the run read under another name is checked");
        store.close();
    }

    @Test
    void aNameAnotherToolWroteThatIsNotValidUtf8DoesNotHoldTheCheckUp() throws Exception {
        Path file = dir.resolve("bytes.db");
        MetricsStore store = store("bytes.db");
        ProbeBuilds.build(store, "app", 1, now - 3 * HOUR, "SUCCESS", "Build=SUCCESS");
        long build1 = count(file, "SELECT id FROM builds WHERE build_number = 1");
        // Java reads the last byte as U+FFFD, so the answer it keeps is for another name than the row's
        execute(file, "INSERT INTO stages (build_id, stage_name, duration_ms, result) VALUES (" + build1
                + ", CAST(X'4275696C6420FF' AS TEXT), 1000, 'SUCCESS')");
        execute(file, "INSERT INTO builds (job_name, build_number, timestamp, duration_ms, result, trigger_type)"
                + " VALUES (CAST(X'6170702DFF' AS TEXT), 1, " + (now - 2 * HOUR) + ", 1000, 'SUCCESS', 'SCM')");
        long other = count(file, "SELECT MAX(id) FROM builds");
        execute(file, "INSERT INTO stages (build_id, stage_name, duration_ms, result) VALUES (" + other + ", 'Build', 1000, 'SUCCESS')");
        ProbeBuilds.build(store, "app", 2, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        store.useStagePattern(PATTERN);
        assertTrue(store.classifyNow(10_000), "the check gets past both rows");
        assertEquals("successful 1, all 1", read(store, PATTERN));
        store.classifier.stop(5000);
        store.close();
    }

    // === what starts it ===

    @Test
    void aReadThatFindsRowsPastTheMarksStartsTheCheck() throws Exception {
        Path file = dir.resolve("behind.db");
        MetricsStore store = store("behind.db");
        ProbeBuilds.build(store, "app", 1, now - 5 * HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        // rows another writer added, which started no check
        execute(file, "INSERT INTO builds (job_name, build_number, timestamp, duration_ms, result, trigger_type)"
                + " VALUES ('app', 2, " + (now - HOUR) + ", 1000, 'SUCCESS', 'SCM')",
                "INSERT INTO stages (build_id, stage_name, duration_ms, result)"
                + " SELECT id, 'Deploy to production', 1000, 'SUCCESS' FROM builds WHERE build_number = 2");
        assertFalse(store.classifier.caughtUp());
        assertEquals("successful 0, all 0, pending 1", read(store, PATTERN));
        assertTrue(caughtUpBySelf(store), "the read started the check");
        assertEquals("successful 1, all 1", read(store, PATTERN));
        // answers another writer left for another pattern
        execute(file, "UPDATE stage_pattern_state SET pattern_key = 'another'");
        assertFalse(store.classifier.caughtUp());
        assertEquals("successful 0, all 0, pending 2", read(store, PATTERN), "every build waits while the answers are for another pattern");
        assertTrue(caughtUpBySelf(store), "the read that found them started the check");
        assertEquals("successful 1, all 1", read(store, PATTERN));
        store.close();
    }

    @Test
    void aRunThatFailsTriesAgainAfterAWaitAndWarnsOnce() throws Exception {
        MetricsStore store = store("retry.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        AtomicInteger failures = new AtomicInteger();
        store.beforeAnswersCommit = () -> {
            if (failures.get() < 2) {
                failures.incrementAndGet();
                throw new IllegalStateException("disk said no");
            }
        };
        List<String> warnings = new ArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    synchronized (warnings) {
                        warnings.add(record.getMessage());
                    }
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        Logger logger = Logger.getLogger(MetricsStore.class.getName());
        logger.addHandler(handler);
        try {
            store.useStagePattern(PATTERN);
            assertTrue(caughtUpBySelf(store), "two failed runs, then a third after waits of one and two seconds");
        } finally {
            logger.removeHandler(handler);
            store.beforeAnswersCommit = null;
        }
        assertEquals(2, failures.get());
        assertEquals(1, warnings.stream().filter(w -> w.contains("trying again")).count(), "one warning: " + warnings);
        assertEquals("successful 1, all 1", read(store, PATTERN));
        store.close();
    }

    /** The store's log records at every level, as level and message, while it is open. */
    private static final class Records extends Handler implements AutoCloseable {
        final List<String> lines = new ArrayList<>();
        private final Logger logger = Logger.getLogger(MetricsStore.class.getName());
        private final Level was = logger.getLevel();

        Records() {
            setLevel(Level.ALL);
            logger.setLevel(Level.ALL);
            logger.addHandler(this);
        }

        @Override
        public synchronized void publish(LogRecord r) {
            lines.add(r.getLevel() + " " + r.getMessage());
        }

        synchronized long count(String part) {
            return lines.stream().filter(l -> l.contains(part)).count();
        }

        synchronized List<String> at(Level level) {
            List<String> out = new ArrayList<>();
            for (String line : lines) {
                if (line.startsWith(level + " ")) {
                    out.add(line);
                }
            }
            return out;
        }

        @Override
        public void flush() {}

        @Override
        public void close() {
            logger.removeHandler(this);
            logger.setLevel(was);
        }
    }

    @Test
    void aStopAsABuildOrAReadAsksForARunThrowsNothingAndWarnsOfNothing() throws Exception {
        MetricsStore store = store("stop.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.classifyNow(store, PATTERN);
        AtomicInteger stops = new AtomicInteger();
        // Jenkins stops, or a stuck pattern is left behind, after a run was asked for and before it is handed over
        store.beforeSubmit = () -> {
            store.classifier.stop(0);
            stops.incrementAndGet();
        };
        long recorded;
        String during;
        try (Records log = new Records()) {
            try {
                recorded = org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                        () -> ProbeBuilds.build(store, "app", 2, now - HOUR + 1, "SUCCESS", "Deploy to production=SUCCESS"),
                        "a build that was saved is not reported as failed");
                during = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> read(store, PATTERN), "nor is a read");
            } finally {
                store.beforeSubmit = null;
            }
            assertTrue(stops.get() >= 2, stops + " stops");
            assertEquals(List.of(), log.at(Level.WARNING), "nothing above FINE");
            assertTrue(log.count("stopped as a run was asked for") > 0, "said at FINE: " + log.at(Level.FINE));
        }
        assertTrue(recorded > 0);
        assertEquals("successful 1, all 1, pending 1", during, "the build waits for the next run");
        assertEquals("successful 2, all 2", counts(store, PATTERN), "which the next trigger starts");
        store.classifier.stop(5000);
        store.close();
    }

    @Test
    void aDatabaseKeptBusyWarnsOnceWithWhyAndSaysWhenTheCheckGoesOn() throws Exception {
        MetricsStore store = store("busy.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        store.writeLockTimeoutMs = 200;
        store.classifier.busyWarnNanos = TimeUnit.MILLISECONDS.toNanos(100);
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // another write keeps the database busy, as a backup tool or a sqlite3 shell holding its lock does
        Thread holder = new Thread(() -> {
            try {
                store.write(conn -> {
                    holding.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return 0;
                }, false);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try (Records log = new Records()) {
            holder.start();
            assertTrue(holding.await(10, TimeUnit.SECONDS));
            store.useStagePattern(PATTERN);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (log.count("trying again") < 2 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(2, log.count("trying again"), "two runs found it busy: " + log.lines);
            assertEquals("successful 0, all 0, pending 1", read(store, PATTERN), "the figures wait meanwhile");
            release.countDown();
            holder.join(10_000);
            assertTrue(caughtUpBySelf(store), "it goes on once the database is free");
            // the run logs that it goes on after the commit that caught it up, so wait for the run
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (log.count("goes on") == 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            List<String> warnings = log.at(Level.WARNING);
            assertEquals(1, warnings.size(), "one warning for the whole time: " + log.lines);
            assertTrue(warnings.get(0).contains("Another write in Jenkins kept the database busy"), "with why: " + warnings);
            assertEquals(1, log.at(Level.INFO).stream().filter(l -> l.contains("goes on")).count(), log.lines.toString());
        }
        assertEquals("successful 1, all 1", read(store, PATTERN));
        // the retries it scheduled while busy go with it, so none runs after the test
        store.classifier.stop(5000);
        store.close();
    }

    @Test
    void checkingTheBoxChecksTheJobNamesRenamedWhileItWasUnchecked() throws Exception {
        Path file = dir.resolve("box.db");
        MetricsStore store = store("box.db");
        ProbeBuilds.build(store, "tool", 1, now - HOUR, "SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        store.useStagePattern(null);
        // renamed by another writer while the box is unchecked
        execute(file, "UPDATE builds SET job_name = 'deploy-prod' WHERE job_name = 'tool'");
        store.useStagePattern(PATTERN);
        assertTrue(caughtUpBySelf(store));
        assertEquals("successful 1, all 1", read(store, PATTERN));
        store.close();
    }

    @Test
    void aStartedStoreAddsTheJobsWithStageRowsAnOlderVersionRecorded() throws Exception {
        Path file = dir.resolve("older.db");
        MetricsStore store = store("older.db");
        ProbeBuilds.build(store, "deploy-prod", 1, now - 2 * HOUR, "SUCCESS");
        ProbeBuilds.build(store, "deploy-prod", 2, now - HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN));
        store.close();
        // a version that knew no staged_jobs recorded the stage row
        execute(file, "DELETE FROM staged_jobs");
        assertEquals("successful 1, all 1", read(store, PATTERN), "without the fact, build 1 goes by its job name");
        MetricsStore started = store("older.db");
        assertEquals("successful 0, all 0", counts(started, PATTERN), "a store that starts sweeps the jobs in");
        assertEquals(1, count(file, "SELECT COUNT(*) FROM staged_jobs"));
        started.close();
    }

    // === when it is stuck ===

    @Test
    void aStuckPatternIsReportedAndAnotherPatternGetsAFreshThread() throws Exception {
        MetricsStore store = store("stuck.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        store.classifier.stuckNanos = TimeUnit.MILLISECONDS.toNanos(300);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.beforeNameTest = holdFirst(held, release);
        try {
            store.useStagePattern("(?i).*deploy.*");
            assertTrue(held.await(60, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!store.isStagePatternStuck("(?i).*deploy.*") && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(store.isStagePatternStuck("(?i).*deploy.*"), "the watchdog saw the name take too long");
            assertFalse(store.isStagePatternStuck(PATTERN));
            // the run is still held, and another pattern does not wait for it
            store.useStagePattern(PATTERN);
            assertTrue(store.classifyNow(20_000), "another pattern is checked on a fresh thread");
            assertEquals("successful 1, all 1", read(store, PATTERN));
            assertFalse(store.isStagePatternStuck(PATTERN));
        } finally {
            release.countDown();
        }
        assertEquals("successful 1, all 1", read(store, PATTERN), "the run left behind wrote nothing over it");
        store.close();
    }

    @Test
    void stoppingWaitsOnlySoLongForARun() throws Exception {
        MetricsStore store = store("stop.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.beforeNameTest = holdFirst(held, release);
        try {
            store.useStagePattern(PATTERN);
            assertTrue(held.await(60, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> store.classifier.stop(500));
        } finally {
            release.countDown();
        }
        store.beforeNameTest = null;
        assertEquals("successful 1, all 1", counts(store, PATTERN), "a later trigger starts a new thread");
        store.close();
    }
}
