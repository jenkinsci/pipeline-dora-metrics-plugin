package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Time to restore when a job's builds overlap follows the job's status as Jenkins shows it:
 * the newest build that has finished decides whether the job is red.
 */
class TimeToRestoreOverlapTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;

    @TempDir
    Path dir;

    private MetricsStore store;
    private long from;
    private long to;
    private long t;
    private int number;
    private int storeNumber;

    @BeforeEach
    void setUp() throws Exception {
        if (store != null) {
            store.close();
        }
        java.nio.file.Path storeDir = dir.resolve("store-" + (++storeNumber));
        java.nio.file.Files.createDirectories(storeDir);
        store = TestStores.at(storeDir);
        number = 0;
        // one whole UTC day in the past, so the trends have exactly one point
        from = LocalDate.now(ZoneOffset.UTC).minusDays(10).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        to = from + 24 * HOUR - 1;
        t = from + 2 * HOUR;
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
            store = null;
        }
    }

    private void build(long startMin, long durationMin, String result) {
        store.insertBuild("svc", ++number, t + startMin * MIN, durationMin * MIN, result, "SCM", "main");
    }

    private DoraCalculator.DoraMetric mttr() {
        return new DoraCalculator(store, null, Collections.emptySet()).medianTimeToRestore(from, to, ".*");
    }

    private DoraCalculator.DoraMetric mttr(long fromMs, boolean stageMode) {
        DoraCalculator calculator = new DoraCalculator(store, null, Collections.emptySet());
        if (stageMode) {
            calculator = calculator.countingStagesOf("Deploy");
            ProbeBuilds.classifyNow(store, "Deploy");
        }
        return calculator.medianTimeToRestore(fromMs, to, ".*");
    }

    private void deployment(long startMin, long durationMin, String result) {
        ProbeBuilds.build(store, "svc", ++number, t + startMin * MIN, durationMin * MIN, result,
                "main", List.of(), "Deploy=" + result);
    }

    /** The day's time to restore in the trends, which should be what the card shows. */
    private Long trendRestoreMs() {
        var days = new DoraCalculator(store, null, Collections.emptySet()).dailyMetrics(from, to, ".*", ZoneOffset.UTC);
        assertEquals(1, days.size());
        return days.values().iterator().next().restoreTimeMs();
    }

    /** #2 is newer and passed before #1 failed, so the job never went red. */
    @Test
    void aNewerPassThatFinishedBeforeTheFailureIsNotItsFix() {
        build(0, 30, "FAILURE");   // #1 0:00 to 0:30
        build(5, 5, "SUCCESS");    // #2 0:05 to 0:10
        assertEquals("N/A", mttr().displayValue, "restored before the failure was known");
    }

    /** #1 hangs until it times out, after the newer #2 passed. The job stays green throughout. */
    @Test
    void aFailureThatLandsAfterANewerPassOpensNothing() {
        build(0, 30, "FAILURE");   // #1 0:00 to 0:30
        build(5, 5, "SUCCESS");    // #2 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #3 0:40 to 0:50
        assertEquals("N/A", mttr().displayValue);
    }

    /** The newer #2 fails first. The older #1 passing late fixes nothing, so the job is red until #3. */
    @Test
    void anOlderPassThatFinishesLateDoesNotFixANewerFailure() {
        build(0, 30, "SUCCESS");   // #1 0:00 to 0:30
        build(5, 5, "FAILURE");    // #2 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #3 0:40 to 0:50
        assertEquals(45 * MIN, mttr().rawValue, 1.0);
    }

    /**
     * #2 passes after the newer #3 has failed, so it ends nothing. The job is red from #1 at 0:20
     * until #4 at 0:50, one restore of 50m from #1's start.
     */
    @Test
    void anOlderPassDoesNotEndFailuresWhenANewerBuildHasAlreadyFailed() {
        build(0, 20, "FAILURE");   // #1 0:00 to 0:20
        build(5, 25, "SUCCESS");   // #2 0:05 to 0:30
        build(10, 15, "FAILURE");  // #3 0:10 to 0:25
        build(40, 10, "SUCCESS");  // #4 0:40 to 0:50
        assertEquals(50 * MIN, mttr().rawValue, 1.0);
        assertEquals(50 * MIN, trendRestoreMs(), "the trends agree with the card");
    }

    /** A failure from before the window stays open while an older build passes late, until #4 fixes it. */
    @Test
    void aFailureFromBeforeTheWindowIsNotFixedByAnOlderPass() {
        build(-180, 1, "FAILURE"); // #1 an hour before the window
        build(0, 30, "SUCCESS");   // #2 0:00 to 0:30
        build(5, 5, "FAILURE");    // #3 0:05 to 0:10
        build(40, 10, "SUCCESS");  // #4 0:40 to 0:50
        assertEquals(230 * MIN, mttr().rawValue, 1.0, "from #1's start to #4's end");
        assertEquals(230 * MIN, trendRestoreMs());
    }

    /** Builds that never overlap: each failure runs until the next pass, and aborted builds neither start nor end it. */
    @Test
    void buildsThatNeverOverlap() {
        build(0, 1, "FAILURE");
        build(10, 20, "SUCCESS");
        build(60, 5, "FAILURE");
        build(70, 1, "ABORTED");
        build(80, 10, "SUCCESS");
        assertEquals(30 * MIN, mttr().rawValue, 1.0);
        assertEquals(30 * MIN, trendRestoreMs());
    }

    @Test
    void recoveryLengthDoesNotChangeWhenPeriodStartsAfterOverlappingSuccess() throws Exception {
        for (boolean stageMode : new boolean[] {false, true}) {
            setUp();
            if (stageMode) {
                deployment(0, 10, "FAILURE");
                deployment(20, 40, "SUCCESS");
                deployment(30, 10, "FAILURE");
                deployment(120, 5, "SUCCESS");
            } else {
                build(0, 10, "FAILURE");
                build(20, 40, "SUCCESS");
                build(30, 10, "FAILURE");
                build(120, 5, "SUCCESS");
            }
            assertEquals(125 * MIN, mttr(t - 120 * MIN, stageMode).rawValue, 1.0, "stageMode=" + stageMode);
            assertEquals(125 * MIN, mttr(t + 90 * MIN, stageMode).rawValue, 1.0, "stageMode=" + stageMode);

        }
    }

    @Test
    void olderFailureFinishingAfterNewerSuccessOpensNothingInShorterPeriod() throws Exception {
        for (boolean stageMode : new boolean[] {false, true}) {
            setUp();
            if (stageMode) {
                deployment(0, 120, "FAILURE");
                deployment(60, 10, "SUCCESS");
            } else {
                build(0, 120, "FAILURE");
                build(60, 10, "SUCCESS");
            }
            assertEquals("N/A", mttr(t - 120 * MIN, stageMode).displayValue, "stageMode=" + stageMode);
            assertEquals("N/A", mttr(t + 30 * MIN, stageMode).displayValue, "stageMode=" + stageMode);
        }
    }

    /** One build of a random history, with the result of its Deploy stage. */
    private record RandomBuild(String job, int number, long start, long duration, String result,
                               String stageResult, String branch, boolean pending) {}

    /** What the build counts as: its own result, or in stage mode its deployment's. */
    private static String counted(RandomBuild b, boolean stageMode) {
        if (!stageMode) {
            return b.result();
        }
        if (b.pending()) {
            return MetricsStore.PENDING;
        }
        if ("FAILURE".equals(b.stageResult())) {
            return "FAILURE";
        }
        if ("SUCCESS".equals(b.stageResult()) || "UNSTABLE".equals(b.stageResult())) {
            return "ABORTED".equals(b.result()) || "NOT_BUILT".equals(b.result()) ? "SUCCESS" : b.result();
        }
        return null;
    }

    /**
     * The recoveries of a period from a walk over the whole history of each job, worked out
     * here from the builds themselves: tracked builds in the order they finished, the
     * newest deciding, a recovery shown only when the build that ended it started in the
     * period and no build not checked yet that could decide it ended before it. Such a
     * build before the period counts only from the settling success, which the same walk
     * finds as the last success before the period that was still the newest finished
     * tracked build when it ended, and counts as ending when the period starts.
     */
    private static List<String> referenceRestores(List<RandomBuild> builds, boolean stageMode, long from, long to) {
        Comparator<RandomBuild> oldestFirst = Comparator.comparingLong(RandomBuild::start)
                .thenComparingInt(RandomBuild::number);
        Map<String, List<RandomBuild>> byJob = new HashMap<>();
        for (RandomBuild b : builds) {
            if (b.branch() == null || "main".equals(b.branch())) {
                byJob.computeIfAbsent(b.job(), k -> new ArrayList<>()).add(b);
            }
        }
        List<String> restores = new ArrayList<>();
        for (List<RandomBuild> jobBuilds : byJob.values()) {
            List<RandomBuild> tracked = new ArrayList<>();
            for (RandomBuild b : jobBuilds) {
                String counted = counted(b, stageMode);
                if ("SUCCESS".equals(counted) || "FAILURE".equals(counted)) {
                    tracked.add(b);
                }
            }
            tracked.sort(Comparator.comparingLong((RandomBuild b) -> b.start() + b.duration()).thenComparing(oldestFirst));
            long settling = Long.MIN_VALUE;
            RandomBuild newestFinished = null;
            for (RandomBuild b : tracked) {
                if ("SUCCESS".equals(counted(b, stageMode)) && b.start() < from
                        && (newestFinished == null || oldestFirst.compare(b, newestFinished) >= 0)) {
                    settling = Math.max(settling, b.start());
                }
                if (newestFinished == null || oldestFirst.compare(b, newestFinished) > 0) {
                    newestFinished = b;
                }
            }
            long firstPendingEnd = Long.MAX_VALUE;
            if (stageMode) {
                for (RandomBuild b : jobBuilds) {
                    if (!b.pending()) {
                        continue;
                    }
                    if (b.start() >= from && b.start() <= to) {
                        firstPendingEnd = Math.min(firstPendingEnd, b.start() + b.duration());
                    } else if (b.start() < from && b.start() >= settling) {
                        firstPendingEnd = Math.min(firstPendingEnd, Math.min(b.start() + b.duration(), from));
                    }
                }
            }
            Long failureStart = null;
            RandomBuild newestFailure = null;
            RandomBuild newestSuccess = null;
            for (RandomBuild b : tracked) {
                if ("FAILURE".equals(counted(b, stageMode))) {
                    if (newestSuccess != null && oldestFirst.compare(newestSuccess, b) > 0) {
                        continue;
                    }
                    failureStart = failureStart == null ? b.start() : Math.min(failureStart, b.start());
                    if (newestFailure == null || oldestFirst.compare(b, newestFailure) > 0) {
                        newestFailure = b;
                    }
                } else {
                    if (newestSuccess == null || oldestFirst.compare(b, newestSuccess) > 0) {
                        newestSuccess = b;
                    }
                    if (failureStart != null && (newestFailure == null || oldestFirst.compare(b, newestFailure) > 0)) {
                        long end = b.start() + b.duration();
                        if (b.start() >= from && b.start() <= to && end < firstPendingEnd) {
                            restores.add(b.start() + ":" + (end - failureStart));
                        }
                        failureStart = null;
                        newestFailure = null;
                    }
                }
            }
        }
        Collections.sort(restores);
        return restores;
    }

    @Test
    void randomOverlappingHistoriesMatchAWholeHistoryWalkInBothModes() throws Exception {
        Random random = new Random(102_2026L);
        String[] results = {"SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "FAILURE", "FAILURE", "FAILURE",
            "UNSTABLE", "ABORTED", "NOT_BUILT"};
        String[] stageResults = {"SUCCESS", "FAILURE", "UNSTABLE", "ABORTED"};
        Map<String, Integer> coverage = new HashMap<>();
        int periods = 0;
        int wrong = 0;
        List<String> firstWrong = new ArrayList<>();
        for (int history = 0; history < 300; history++) {
            List<RandomBuild> builds = new ArrayList<>();
            for (String job : new String[] {"svc", "other"}) {
                long start = random.nextInt(31);
                for (int i = 1; i <= 8; i++) {
                    start += random.nextInt(31);
                    String result = results[random.nextInt(results.length)];
                    String stageResult = random.nextInt(4) == 0
                            ? stageResults[random.nextInt(stageResults.length)] : result;
                    String branch = switch (random.nextInt(5)) {
                        case 0 -> "feature";
                        case 1 -> null;
                        default -> "main";
                    };
                    boolean pending = random.nextInt(5) == 0;
                    builds.add(new RandomBuild(job, i, t + start * MIN, (1 + random.nextInt(90)) * MIN,
                            result, stageResult, branch, pending));
                    coverage.merge(result, 1, Integer::sum);
                    coverage.merge("branch:" + branch, 1, Integer::sum);
                    if (pending) {
                        coverage.merge("pending", 1, Integer::sum);
                    }
                }
            }
            List<Long> starts = builds.stream().map(RandomBuild::start).distinct().sorted().toList();
            List<Long> periodStarts = new ArrayList<>();
            periodStarts.add(t - HOUR);
            for (int i = 0; i < starts.size(); i++) {
                periodStarts.add(starts.get(i));
                if (i + 1 < starts.size() && starts.get(i + 1) - starts.get(i) > 1) {
                    periodStarts.add((starts.get(i) + starts.get(i + 1)) / 2);
                }
            }
            periodStarts.add(starts.get(starts.size() - 1) + 30 * MIN);
            for (boolean stageMode : new boolean[] {false, true}) {
                setUp();
                // builds not checked yet are recorded last, as an import adds them
                List<RandomBuild> recorded = new ArrayList<>(builds);
                recorded.sort(Comparator.comparing(RandomBuild::pending));
                for (RandomBuild b : recorded) {
                    ProbeBuilds.build(store, b.job(), b.number(), b.start(), b.duration(), b.result(),
                            b.branch(), List.of(), "Deploy=" + b.stageResult());
                }
                DoraGlobalConfiguration config = new DoraGlobalConfiguration() {
                    @Override
                    public synchronized void load() {
                    }
                };
                config.setTrackAllBranches(false);
                config.setProductionBranchPattern("main");
                DoraCalculator calculator = new DoraCalculator(store, config, Collections.emptySet());
                if (stageMode) {
                    long checked = builds.stream().filter(b -> !b.pending()).count();
                    ProbeBuilds.classifyUpTo(store, "Deploy", checked);
                    calculator = calculator.countingStagesOf("Deploy");
                }
                for (long periodStart : periodStarts) {
                    periods++;
                    List<String> expected = referenceRestores(builds, stageMode, periodStart, to);
                    List<String> actual = new ArrayList<>();
                    for (long[] restore : calculator.restoreTimes(periodStart, to, ".*")) {
                        actual.add(restore[0] + ":" + restore[1]);
                    }
                    Collections.sort(actual);
                    if (!expected.equals(actual)) {
                        wrong++;
                        if (firstWrong.size() < 5) {
                            firstWrong.add("history=" + history + " stageMode=" + stageMode
                                    + " periodStart=" + periodStart + " expected " + expected + " but was " + actual);
                        }
                    }
                }
            }
        }
        for (String kind : new String[] {"UNSTABLE", "ABORTED", "pending", "branch:feature", "branch:null"}) {
            assertTrue(coverage.getOrDefault(kind, 0) > 0, "the histories cover " + kind + ": " + coverage);
        }
        assertEquals(0, wrong, wrong + " of " + periods + " periods wrong: " + firstWrong);
    }
}
