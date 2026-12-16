package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which build is a production deployment, and with which result, as the store works it out: a
 * deploy stage retried in one build, several deploy stages, a pipeline build that failed before
 * its first stage, and stage names that are very long or that a pattern cannot handle.
 */
class DeploymentRuleTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final String PATTERN = "(?i).*deploy.*prod.*";
    private static final JobScope ALL = JobScope.excluding(Set.of());

    @TempDir
    Path dir;

    private final long now = System.currentTimeMillis();

    private MetricsStore store(String file) {
        return new MetricsStore("jdbc:sqlite:" + dir.resolve(file));
    }

    /**
     * The deployments of the last day as successful and all, all being the ones that passed, were
     * unstable or failed, once every name is checked against {@code pattern}.
     */
    private String counts(MetricsStore store, String pattern) {
        ProbeBuilds.classifyNow(store, pattern);
        return read(store, pattern);
    }

    /** As above, as the answers are now, and with the builds not checked yet when there are any. */
    private String read(MetricsStore store, String pattern) {
        long[] counts = store.countStageDeployments(now - DAY, now, ".*", ALL, null, pattern);
        return "successful " + counts[MetricsStore.SUCCESSFUL_DEPLOYMENTS] + ", all " + counts[MetricsStore.DEPLOYMENTS]
                + (counts[MetricsStore.PENDING_BUILDS] > 0 ? ", pending " + counts[MetricsStore.PENDING_BUILDS] : "");
    }

    /** What {@code read} gave, or that it was still waiting after 20 seconds. */
    private static String within20Seconds(Future<String> read) throws Exception {
        try {
            return read.get(20, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            return "still waiting after 20 seconds";
        }
    }

    /** The deployments of the last day, each as job#number=result, once every name is checked against {@code pattern}. */
    private String deployments(MetricsStore store, String pattern) {
        ProbeBuilds.classifyNow(store, pattern);
        List<String> found = new ArrayList<>();
        for (MetricsStore.BuildRecord b : store.stageDeployments(null, now - DAY, now, ALL, pattern)) {
            found.add(b.jobName + "#" + b.buildNumber + "=" + b.result);
        }
        return String.join(" ", found);
    }

    /** The warnings the store logs while {@code body} runs. */
    private static List<String> warnings(ThrowingRunnable body) throws Exception {
        List<String> warnings = java.util.Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warnings.add(record.getMessage());
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(MetricsStore.class.getName());
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return warnings;
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    void aDeployStageRetriedAfterAFailureFollowsTheBuild() {
        MetricsStore store = store("retry.db");
        // retry(2) { stage('Deploy to production') {...} } stores one row per attempt, newest first
        ProbeBuilds.build(store, "app", 1, now - 3 * HOUR, "SUCCESS",
                "Deploy to production=SUCCESS", "Deploy to production=FAILURE", "Build=SUCCESS");
        // the retry passed, then a later stage failed the build
        ProbeBuilds.build(store, "app", 2, now - 2 * HOUR, "FAILURE",
                "Smoke test=FAILURE", "Deploy to production=SUCCESS", "Deploy to production=FAILURE", "Build=SUCCESS");
        assertEquals("successful 1, all 2", counts(store, PATTERN));
        assertEquals("app#1=SUCCESS app#2=FAILURE", deployments(store, PATTERN));
        store.close();
    }

    @Test
    void aDeployStageThatNeverPassedFailsTheDeploymentEvenWhenAnotherPassed() {
        MetricsStore store = store("two.db");
        // catchError keeps the build green when one region fails
        ProbeBuilds.build(store, "app", 1, now - 3 * HOUR, "SUCCESS",
                "Deploy to production-us=FAILURE", "Deploy to production-eu=SUCCESS");
        ProbeBuilds.build(store, "app", 2, now - 2 * HOUR, "FAILURE",
                "Deploy to production-us=SUCCESS", "Deploy to production-eu=FAILURE");
        ProbeBuilds.build(store, "app", 3, now - HOUR, "UNSTABLE",
                "Deploy to production-us=UNSTABLE", "Deploy to production-eu=FAILURE");
        // each region passed, one of them on its second attempt
        ProbeBuilds.build(store, "app", 4, now - HOUR / 2, "SUCCESS",
                "Deploy to production-us=SUCCESS", "Deploy to production-eu=SUCCESS", "Deploy to production-eu=FAILURE");
        assertEquals("successful 1, all 4", counts(store, PATTERN));
        assertEquals("app#1=FAILURE app#2=FAILURE app#3=FAILURE app#4=SUCCESS", deployments(store, PATTERN));
        store.close();
    }

    @Test
    void anAbortedOrNotBuiltBuildWhoseDeployStagesPassedIsASuccessfulDeployment() {
        MetricsStore store = store("aborted.db");
        // aborted after its deploy passed, as by a later input step, a timeout or a newer build
        ProbeBuilds.build(store, "passed", 1, now - 5 * HOUR, "ABORTED", "Deploy to production=SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(store, "passed", 2, now - 4 * HOUR, "NOT_BUILT", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "retried", 1, now - 4 * HOUR, "ABORTED", "Deploy to production=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "failed", 1, now - 3 * HOUR, "ABORTED", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "region", 1, now - 3 * HOUR, "ABORTED",
                "Deploy to production-us=FAILURE", "Deploy to production-eu=SUCCESS");
        // a deploy cut short deployed nothing, whatever the build did
        ProbeBuilds.build(store, "cut", 1, now - 2 * HOUR, "ABORTED", "Deploy to production=ABORTED");
        ProbeBuilds.build(store, "cut", 2, now - HOUR, "ABORTED", "Deploy to production-eu=SUCCESS", "Deploy to production-us=ABORTED");
        ProbeBuilds.build(store, "unstable", 1, now - HOUR, "UNSTABLE", "Deploy to production=SUCCESS");
        assertEquals("successful 4, all 7", counts(store, PATTERN));
        assertEquals("cut#2=SUCCESS failed#1=FAILURE passed#1=SUCCESS passed#2=SUCCESS region#1=FAILURE retried#1=SUCCESS unstable#1=UNSTABLE",
                sorted(deployments(store, PATTERN)));
        store.close();
    }

    @Test
    void aDeploymentFailedOnlyWhenEveryDeployStageThatRanFailed() {
        MetricsStore store = store("failed.db");
        ProbeBuilds.build(store, "one", 1, now - 3 * HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "two", 1, now - 3 * HOUR, "SUCCESS",
                "Deploy to production-us=FAILURE", "Deploy to production-eu=FAILURE");
        // an aborted or skipped attempt does not count either way
        ProbeBuilds.build(store, "cut", 1, now - 2 * HOUR, "SUCCESS",
                "Deploy to production=ABORTED", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "cut", 2, now - HOUR, "SUCCESS",
                "Deploy to production=NOT_BUILT", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "cut", 3, now - HOUR / 2, "SUCCESS", "Deploy to production=ABORTED");
        assertEquals("successful 1, all 4", counts(store, PATTERN));
        assertEquals("cut#1=FAILURE cut#2=SUCCESS one#1=FAILURE two#1=FAILURE", sorted(deployments(store, PATTERN)));
        store.close();
    }

    private static String sorted(String found) {
        List<String> parts = new ArrayList<>(List.of(found.split(" ")));
        parts.sort(null);
        return String.join(" ", parts);
    }

    @Test
    void aPipelineBuildThatFailedBeforeItsFirstStageDeployedNothing() {
        MetricsStore store = store("nostage.db");
        ProbeBuilds.build(store, "app-deploy-prod", 1, now - 3 * HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=SUCCESS");
        // a Jenkinsfile that did not compile, or a library that did not load: FAILURE and not one stage row
        ProbeBuilds.build(store, "app-deploy-prod", 2, now - 2 * HOUR, "FAILURE");
        ProbeBuilds.build(store, "app-deploy-prod", 3, now - HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=SUCCESS");
        // a pipeline whose only staged build is long before the period
        ProbeBuilds.build(store, "old-deploy-prod", 1, now - 40 * DAY, "SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(store, "old-deploy-prod", 2, now - HOUR, "FAILURE");
        // a freestyle job never records a stage, so its name decides
        ProbeBuilds.build(store, "deploy-prod-freestyle", 1, now - HOUR, "SUCCESS");
        ProbeBuilds.build(store, "deploy-prod-freestyle", 2, now - HOUR / 2, "FAILURE");
        assertEquals("successful 3, all 4", counts(store, PATTERN));
        assertEquals("app-deploy-prod#1=SUCCESS app-deploy-prod#3=SUCCESS deploy-prod-freestyle#1=SUCCESS deploy-prod-freestyle#2=FAILURE",
                sorted(deployments(store, PATTERN)));
        store.close();
    }

    @Test
    void aStageNameLongerThan256CharactersNeverCounts() {
        MetricsStore store = store("cap.db");
        String head = "Deploy to production ";
        ProbeBuilds.build(store, "fits", 1, now - 2 * HOUR, "SUCCESS", head + "x".repeat(256 - head.length()) + "=SUCCESS");
        ProbeBuilds.build(store, "too-long", 1, now - HOUR, "SUCCESS", head + "x".repeat(257 - head.length()) + "=SUCCESS");
        // 256 characters that are 512 UTF-16 units, as SQL counts them
        ProbeBuilds.build(store, "wide", 1, now - HOUR + 1, "SUCCESS", head + "\ud83d\ude80".repeat(256 - head.length()) + "=SUCCESS");
        ProbeBuilds.build(store, "too-long-job-" + "x".repeat(250) + "-deploy-prod", 1, now - HOUR + 2, "SUCCESS");
        // the 275 characters of this job name are 275 bytes, so it reaches the check, which answers no match
        assertEquals("successful 2, all 2", counts(store, "(?i).*deploy.*prod.*"), "and no build is left pending");
        assertEquals(5, store.classifier.namesTested.get(), "two stage names and three job names are tested, and no longer one");
        assertEquals("fits#1=SUCCESS wide#1=SUCCESS", deployments(store, "(?i).*deploy.*prod.*"));
        assertEquals(2, store.checkStageNames("Deploy to production.*").names.size());
        store.close();
    }

    @Test
    void aLongStageNameDoesNotStallStageModeReads() throws Exception {
        MetricsStore store = store("long.db");
        ProbeBuilds.build(store, "app", 1, now - 2 * HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=SUCCESS");
        // any Jenkinsfile author names a stage: 60,000 characters with no "prod" in it
        ProbeBuilds.build(store, "other", 1, now - HOUR, "SUCCESS", "deploy".repeat(10_000) + "=SUCCESS");
        assertEquals(List.of("Build"), store.checkStageNames("Build").names);
        long start = System.nanoTime();
        String alone = counts(store, PATTERN);
        long aloneMs = (System.nanoTime() - start) / 1_000_000;
        start = System.nanoTime();
        String other = counts(store, "Build");
        long otherMs = (System.nanoTime() - start) / 1_000_000;
        assertAll(
                () -> assertEquals("successful 1, all 1", alone),
                () -> assertEquals("successful 1, all 1", other),
                () -> assertTrue(aloneMs < 2000, "checking the names and one stage-mode read took " + aloneMs + " ms"),
                () -> assertTrue(otherMs < 2000, "checking them again for another pattern and a read took " + otherMs + " ms"));
        store.close();
    }

    @Test
    void aRepeatedGroupPatternOnALongStageNameGivesACount() throws Exception {
        MetricsStore store = store("group.db");
        ProbeBuilds.build(store, "app", 1, now - 2 * HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "other", 1, now - HOUR, "SUCCESS", "deploy ".repeat(20_000) + "=SUCCESS");
        Object[] outcome = new Object[1];
        // a thread of default stack size, as a request thread has
        Thread reader = new Thread(() -> {
            try {
                outcome[0] = counts(store, "(?i)(deploy\\s*)+(to\\s*)?prod.*");
            } catch (Throwable t) {
                outcome[0] = t;
            }
        });
        reader.start();
        reader.join(120_000);
        assertEquals("successful 1, all 1", String.valueOf(outcome[0]));
        store.close();
    }

    @Test
    void aNameThePatternOverflowsTheStackOnCountsAsNoMatchWithOneWarning() throws Exception {
        MetricsStore store = store("stack.db");
        ProbeBuilds.build(store, "app", 1, now - 2 * HOUR, "SUCCESS", "abc=SUCCESS");
        // 256 characters, short enough to be tested, and deep enough for (a|b)*c to overflow a small stack
        ProbeBuilds.build(store, "other", 1, now - HOUR, "SUCCESS", "ab".repeat(128) + "=SUCCESS");
        List<Object> outcomes = new ArrayList<>();
        // the background check tests the names on a thread of its own, given a small stack here
        StageNameClassifier.threadStackBytes = 256 * 1024;
        List<String> warnings;
        try {
            warnings = warnings(() -> {
                for (int read = 0; read < 2; read++) {
                    outcomes.add(counts(store, "(a|b)*c"));
                }
            });
        } finally {
            StageNameClassifier.threadStackBytes = 0;
        }
        assertEquals("[successful 1, all 1, successful 1, all 1]", outcomes.toString());
        assertEquals(1, warnings.stream().filter(w -> w.contains("(a|b)*c") && w.contains("overflowed the stack")).count(),
                "one warning for the pattern: " + warnings);
        store.close();
    }

    @Test
    void aNameThePatternTakesTooLongOnCountsAsNoMatchWithOneWarning() throws Exception {
        MetricsStore store = store("slow.db");
        ProbeBuilds.build(store, "app", 1, now - 2 * HOUR, "SUCCESS", "Deploy to production=SUCCESS");
        // a short name the second branch of the pattern takes seconds on, without the budget
        ProbeBuilds.build(store, "other", 1, now - HOUR, "SUCCESS", "Deploy to prod " + "a".repeat(60) + "!=SUCCESS");
        ProbeBuilds.build(store, "third", 1, now - HOUR + 1, "SUCCESS", "Deploy to prod " + "a".repeat(61) + "!=SUCCESS");
        String pattern = "Deploy to production|(?i)deploy to prod (.*a){12}$";
        long[] took = new long[2];
        String[] counted = new String[2];
        List<String> warnings = warnings(() -> assertTimeoutPreemptively(java.time.Duration.ofSeconds(60), () -> {
            for (int i = 0; i < 2; i++) {
                long start = System.nanoTime();
                counted[i] = counts(i == 0 ? store : store("slow.db"), pattern);
                took[i] = (System.nanoTime() - start) / 1_000_000;
            }
        }));
        assertEquals("[successful 1, all 1, successful 1, all 1]", java.util.Arrays.toString(counted),
                "checked, then read from the answers kept in the file by another store");
        assertTrue(took[0] < 5000 && took[1] < 5000, "checking and reading took " + java.util.Arrays.toString(took) + " ms");
        assertEquals(1, warnings.stream().filter(w -> w.contains(pattern) && w.contains("read more than 1000000 characters of a name")).count(),
                "one warning for the pattern: " + warnings);
        store.close();
    }

    @Test
    void eachNameIsTestedOncePerPattern() {
        MetricsStore store = store("once.db");
        for (int i = 1; i <= 5; i++) {
            ProbeBuilds.build(store, "app", i, now - 10 * HOUR + i, "SUCCESS", "Build=SUCCESS", "Deploy to prod " + (i % 3) + "=SUCCESS");
        }
        ProbeBuilds.build(store, "tool", 1, now - 9 * HOUR, "SUCCESS");
        // four stage names and two job names
        assertEquals("successful 5, all 5", counts(store, PATTERN));
        assertEquals(6, store.classifier.namesTested.get(), "each name once");
        assertEquals("successful 5, all 5", counts(store, PATTERN));
        deployments(store, PATTERN);
        store.leadTimes(now - DAY, now, ".*", ALL, null, PATTERN);
        store.checkStageNames(PATTERN);
        assertEquals(6, store.classifier.namesTested.get(), "no name again while nothing new is recorded, and the check uses none");
        ProbeBuilds.build(store, "app", 6, now - 8 * HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to prod 9=SUCCESS");
        assertEquals("successful 6, all 6", counts(store, PATTERN));
        assertEquals(7, store.classifier.namesTested.get(), "only the new name");
        assertEquals("successful 0, all 0", counts(store, "Ship"));
        assertEquals(7 + 7, store.classifier.namesTested.get(), "each name once for another pattern");
        store.close();

        // the answers are kept in the file, so another store on it tests nothing
        MetricsStore again = store("once.db");
        assertEquals("successful 0, all 0", counts(again, "Ship"));
        assertEquals(0, again.classifier.namesTested.get(), "the answers are in the file");
        again.close();
    }

    @Test
    void testingNamesHoldsUpNoRead() throws Exception {
        MetricsStore store = store("lock.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=SUCCESS");
        CountDownLatch testing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.beforeNameTest = () -> {
            testing.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            store.useStagePattern(PATTERN);
            assertTrue(testing.await(60, TimeUnit.SECONDS), "the background check is testing names");
            Future<String> read = pool.submit(() -> read(store, PATTERN));
            assertEquals("successful 0, all 0, pending 1", within20Seconds(read),
                    "a read answers while a name is tested, leaving the build it has not reached out and counting it");
            Future<String> other = pool.submit(() -> read(store, "Build"));
            assertEquals("successful 0, all 0, pending 1", within20Seconds(other), "and so does a read with another pattern");
        } finally {
            store.beforeNameTest = null;
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals("successful 1, all 1", counts(store, PATTERN));
        store.close();
    }

    @Test
    void aCheckWaitingToWriteHoldsUpNoReadAndTriesAgain() throws Exception {
        MetricsStore store = store("busy.db");
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=SUCCESS");
        store.writeLockTimeoutMs = 200;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            pool.submit(() -> {
                store.holdWriteLockUntil(held, release);
                return null;
            });
            assertTrue(held.await(60, TimeUnit.SECONDS));
            store.useStagePattern(PATTERN);
            Future<String> read = pool.submit(() -> read(store, PATTERN));
            String during = within20Seconds(read);
            assertTrue(during.startsWith("successful 0, all 0, pending 1"), "a read answers while the check cannot write: " + during);
            assertTrue(store.health().writeOutage() == null, "a busy lock the check tries again is no outage");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        // nothing else triggers it: the stopped run queued itself again
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!store.classifier.caughtUp() && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("successful 1, all 1", read(store, PATTERN), "the run tried again after its wait");
        store.close();
    }

    @Test
    void aJobThatRecordsItsFirstStageNoLongerCountsByItsName() {
        MetricsStore store = store("first-stage.db");
        ProbeBuilds.build(store, "deploy-prod", 1, now - 3 * HOUR, "SUCCESS");
        assertEquals("successful 1, all 1", counts(store, PATTERN), "a job that never ran a stage counts by its name");
        ProbeBuilds.build(store, "deploy-prod", 2, now - 2 * HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN), "now a Pipeline whose stages deploy nothing");
        store.close();
    }

    @Test
    void aBuildWithStagesNeverCountsByItsJobNameEvenWhenItsJobIsNotKnownToHaveStages() throws Exception {
        MetricsStore store = store("listed.db");
        ProbeBuilds.build(store, "deploy-prod", 1, now - 2 * HOUR, "SUCCESS");
        ProbeBuilds.build(store, "deploy-prod", 2, now - HOUR, "SUCCESS", "Build=SUCCESS");
        assertEquals("successful 0, all 0", counts(store, PATTERN), "a job that recorded a stage never counts by its name");
        // as a file an older release wrote leaves it, before the background check adds the job
        try (java.sql.Connection conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("listed.db"));
             java.sql.Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM staged_jobs");
        }
        assertEquals("successful 1, all 1", read(store, PATTERN), "build 1 counts by its job name, build 2 ran stages");
        store.close();
    }

    @Test
    void namesWithQuotesBackslashesAndControlCharactersAreMatchedExactly() {
        MetricsStore store = store("quotes.db");
        String[] names = {"Deploy \"prod\"", "Deploy to prod \\ eu", "Deploy to prod\tnext", "Deploy to prod\u0001", "Deploy to prod \u00e9",
                "Deploy to prod [x]"};
        for (int i = 0; i < names.length; i++) {
            ProbeBuilds.build(store, "app", i + 1, now - 10 * HOUR + i, "SUCCESS", names[i] + "=SUCCESS");
        }
        ProbeBuilds.build(store, "deploy \"prod\" \\ job", 1, now - 9 * HOUR, "SUCCESS");
        ProbeBuilds.build(store, "near miss", 1, now - 9 * HOUR + 1, "SUCCESS", "Deploy to pro=SUCCESS");
        assertEquals("successful 7, all 7", counts(store, PATTERN));
        assertEquals(java.util.Arrays.stream(names).sorted().toList(), store.checkStageNames(PATTERN).names,
                "each name matched as it is stored");
        store.close();
    }

    @Test
    void aRenamedOrDeletedJobIsMatchedByTheNameItHasNow() {
        MetricsStore store = store("rename.db");
        ProbeBuilds.build(store, "tool", 1, now - 2 * HOUR, "SUCCESS");
        ProbeBuilds.build(store, "deploy-prod-old", 1, now - HOUR, "SUCCESS");
        assertEquals("successful 1, all 1", counts(store, PATTERN));
        assertTrue(store.renameJob("tool", "deploy-prod-tool"));
        assertEquals("successful 2, all 2", counts(store, PATTERN), "the new name matches");
        store.detachDeletedJob("deploy-prod-old", now);
        assertEquals("successful 2, all 2", counts(store, PATTERN), "the deleted job is kept under a name that still matches");
        assertTrue(store.renameJob("deploy-prod-tool", "tool"));
        assertEquals("successful 1, all 1", counts(store, PATTERN), "the old name is no longer stored");
        store.close();
    }

    @Test
    void aFileWithFewerRowsThanBeforeIsReadAfresh() throws Exception {
        Path live = dir.resolve("fewer.db");
        Path smaller = dir.resolve("smaller.db");
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + live);
        for (int i = 1; i <= 3; i++) {
            ProbeBuilds.build(store, "app", i, now - 10 * HOUR + i, "SUCCESS", "Build=SUCCESS", "Deploy to prod-a=SUCCESS");
        }
        assertEquals(List.of("Deploy to prod-a"), store.checkStageNames(PATTERN).names);
        MetricsStore other = new MetricsStore("jdbc:sqlite:" + smaller);
        ProbeBuilds.build(other, "app", 1, now - HOUR, "SUCCESS", "Deploy to prod-b=SUCCESS");
        other.close();
        store.close();
        // as a restore from an older backup leaves it, read by a store that never failed to read
        Files.move(smaller, live, StandardCopyOption.REPLACE_EXISTING);
        assertEquals(List.of("Deploy to prod-b"), store.checkStageNames(PATTERN).names);
        assertEquals("successful 1, all 1", counts(store, PATTERN));
    }

    @Test
    void aDatabaseReplacedWhileItCouldNotBeReadIsReadAfresh() throws Exception {
        Path live = dir.resolve("live.db");
        Path restored = dir.resolve("restored.db");
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + live);
        ProbeBuilds.build(store, "app", 1, now - HOUR, "SUCCESS", "Deploy to prod-a=SUCCESS");
        assertEquals(List.of("Deploy to prod-a"), store.checkStageNames(PATTERN).names);

        MetricsStore other = new MetricsStore("jdbc:sqlite:" + restored);
        ProbeBuilds.build(other, "app", 1, now - 2 * HOUR, "SUCCESS", "Build=SUCCESS");
        ProbeBuilds.build(other, "app", 2, now - HOUR, "SUCCESS", "Deploy to prod-b=SUCCESS");
        other.close();
        store.close();

        // a store that cannot be read, then another file in its place with as many stages or more,
        // as a restore from a backup leaves it where the file system gives no identity to compare
        Files.setPosixFilePermissions(live, PosixFilePermissions.fromString("---------"));
        assertThrows(StoreUnavailableException.class, () -> store.checkStageNames(PATTERN));
        Files.move(restored, live, StandardCopyOption.REPLACE_EXISTING);
        assertEquals(List.of("Deploy to prod-b"), store.checkStageNames(PATTERN).names, "the names of the file there now");
        assertEquals("successful 1, all 1", counts(store, PATTERN));
    }
}
