package io.jenkins.plugins.dorametrics.store;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.function.Function;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The figures of a period while the background check has not reached every build. A figure may
 * leave out what is not checked yet, and then the period counts those builds, but every lead time
 * and every recovery it shows is the one it has once every build is checked.
 */
class PendingFiguresTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final JobScope ALL = JobScope.excluding(Set.of());
    private static final String DEP = "Deploy to production";
    private static final long NOW = 1_797_000_000_000L;
    private static final long FROM = NOW - 30 * DAY;

    @TempDir
    Path dir;

    private MetricsStore store(String file) {
        return new MetricsStore("jdbc:sqlite:" + dir.resolve(file));
    }

    /** Lets the background check go only as far as these ids, and waits for it to get there. */
    private static void checkUpTo(MetricsStore store, String pattern, long stages, long builds) {
        store.classifier.stagesLimit = stages;
        store.classifier.buildsLimit = builds;
        ProbeBuilds.classifyNow(store, pattern);
    }

    private static long stageIdOf(MetricsStore store, long buildId) {
        return store.read(conn -> {
            try (java.sql.PreparedStatement ps = conn.prepareStatement("SELECT MAX(id) FROM stages WHERE build_id = ?")) {
                ps.setLong(1, buildId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }

    private static List<MetricsStore.CommitRow> commitAt(long at) {
        return List.of(new MetricsStore.CommitRow("c" + at, at));
    }

    private static DoraCalculator calculator(MetricsStore store) {
        return new DoraCalculator(store, null, Set.of()).countingStagesOf(DEP);
    }

    @Test
    void aBuildThatStartedFirstAndIsRecordedLastLeavesTheLeadTimeAfterItOut() {
        MetricsStore store = store("e1.db");
        // the second build starts an hour later and ends first, so it is recorded first
        long second = ProbeBuilds.build(store, "ov", 2, NOW - 10 * HOUR, HOUR / 2, "SUCCESS", null,
                commitAt(NOW - 10 * HOUR - HOUR / 2), DEP + "=SUCCESS");
        ProbeBuilds.build(store, "ov", 1, NOW - 11 * HOUR, 5 * HOUR, "SUCCESS", null, commitAt(NOW - 12 * HOUR), DEP + "=SUCCESS");
        checkUpTo(store, DEP, stageIdOf(store, second), Long.MAX_VALUE);
        DoraCalculator pending = calculator(store);
        assertEquals("N/A", pending.leadTimeForChanges(FROM, NOW, ".*").displayValue,
                "the lead time of #2 is not 2.5 hours: #1 may have deployed the commit before it");
        // the frequency counts the build in the period, as the overview reads it
        assertEquals(1, pending.deploymentFrequency(FROM, NOW, ".*").rawValue * 30, 1e-9);
        assertEquals(1, pending.pendingBuilds());

        checkUpTo(store, DEP, Long.MAX_VALUE, Long.MAX_VALUE);
        DoraCalculator checked = calculator(store);
        assertEquals(3.5 * HOUR, checked.leadTimeForChanges(FROM, NOW, ".*").rawValue, "6 and 1 hours");
        assertEquals(0, checked.pendingBuilds());
        store.close();
    }

    @Test
    void aBuildNotCheckedBeforeThePeriodIsCountedWhenALeadTimeInThePeriodCouldStartFromIt() {
        MetricsStore store = store("e3.db");
        ProbeBuilds.build(store, "fl", 1, FROM - 5 * HOUR, HOUR / 2, "FAILURE", null, commitAt(FROM - 6 * HOUR), DEP + "=FAILURE");
        long third = ProbeBuilds.build(store, "fl", 3, FROM + 2 * HOUR, HOUR / 2, "SUCCESS", null, commitAt(FROM + HOUR),
                DEP + "=SUCCESS");
        // imported last, before the period
        ProbeBuilds.build(store, "fl", 2, FROM - 3 * HOUR, HOUR / 2, "SUCCESS", null, commitAt(FROM - 4 * HOUR), DEP + "=SUCCESS");
        checkUpTo(store, DEP, stageIdOf(store, third), Long.MAX_VALUE);
        DoraCalculator pending = calculator(store);
        assertEquals("N/A", pending.leadTimeForChanges(FROM, NOW, ".*").displayValue,
                "the lead time of #3 is not 8.5 hours: #2 may have deployed the commits before it");
        assertEquals(1, pending.pendingBuilds(), "the build before the period is counted, though the period has none");

        checkUpTo(store, DEP, Long.MAX_VALUE, Long.MAX_VALUE);
        DoraCalculator checked = calculator(store);
        assertEquals(1.5 * HOUR, checked.leadTimeForChanges(FROM, NOW, ".*").rawValue);
        assertEquals(0, checked.pendingBuilds());
        store.close();
    }

    @Test
    void aBuildNotCheckedBeforeThePeriodLeavesOutTheRecoveryItCouldChange() {
        MetricsStore store = store("e2.db");
        ProbeBuilds.build(store, "rc", 1, FROM - HOUR, HOUR / 4, "FAILURE", null, List.of(), DEP + "=FAILURE");
        ProbeBuilds.build(store, "rc", 3, FROM + HOUR, HOUR / 2, "FAILURE", null, List.of(), DEP + "=FAILURE");
        long fourth = ProbeBuilds.build(store, "rc", 4, FROM + 3 * HOUR, HOUR / 2, "SUCCESS", null, List.of(), DEP + "=SUCCESS");
        // imported last, before the period, it ended the failure of #1
        ProbeBuilds.build(store, "rc", 2, FROM - HOUR / 2, HOUR / 4, "SUCCESS", null, List.of(), DEP + "=SUCCESS");
        checkUpTo(store, DEP, stageIdOf(store, fourth), Long.MAX_VALUE);
        DoraCalculator pending = calculator(store);
        assertEquals("N/A", pending.medianTimeToRestore(FROM, NOW, ".*").displayValue,
                "the recovery #4 ends is not 4.5 hours: #2 may have ended the failure of #1 before the period");
        assertEquals(1, pending.pendingBuilds(), "the build before the period is counted, though the period has none");

        checkUpTo(store, DEP, Long.MAX_VALUE, Long.MAX_VALUE);
        DoraCalculator checked = calculator(store);
        assertEquals(2.5 * HOUR, checked.medianTimeToRestore(FROM, NOW, ".*").rawValue, "from the start of #3 to the end of #4");
        assertEquals(0, checked.pendingBuilds());
        store.close();
    }

    @Test
    void aBuildNotCheckedThatStartedBeforeThePeriodLeavesOutEveryRecoveryOfItsJobWhateverItsEnd() {
        MetricsStore store = store("e4.db");
        // ok: a failed deployment long before the period, then in it a failure and a green deployment ending 3 hours in
        ProbeBuilds.build(store, "ok", 1, FROM - 10 * HOUR, HOUR / 2, "FAILURE", null, List.of(), DEP + "=FAILURE");
        ProbeBuilds.build(store, "ok", 3, FROM + HOUR, HOUR / 2, "FAILURE", null, List.of(), DEP + "=FAILURE");
        long okLast = ProbeBuilds.build(store, "ok", 4, FROM + 2 * HOUR, HOUR, "SUCCESS", null, List.of(), DEP + "=SUCCESS");
        // ko: nothing failed before the period, then the same in it
        ProbeBuilds.build(store, "ko", 2, FROM + HOUR, HOUR / 2, "FAILURE", null, List.of(), DEP + "=FAILURE");
        long koLast = ProbeBuilds.build(store, "ko", 3, FROM + 2 * HOUR, HOUR, "SUCCESS", null, List.of(), DEP + "=SUCCESS");
        // recorded last, as an import does: each started an hour before the period and ran 20 hours
        ProbeBuilds.build(store, "ok", 2, FROM - HOUR, 20 * HOUR, "SUCCESS", null, List.of(), DEP + "=SUCCESS");
        ProbeBuilds.build(store, "ko", 1, FROM - HOUR, 20 * HOUR, "FAILURE", null, List.of(), DEP + "=FAILURE");
        checkUpTo(store, DEP, Math.max(stageIdOf(store, okLast), stageIdOf(store, koLast)), Long.MAX_VALUE);
        List<String> okWaiting = restoreRows(store, "ok");
        List<String> koWaiting = restoreRows(store, "ko");
        DoraCalculator ok = calculator(store);
        DoraCalculator ko = calculator(store);
        assertEquals("N/A", ok.medianTimeToRestore(FROM, NOW, "ok").displayValue,
                "the recovery #4 ends is not 13 hours: #2 may have ended the failure of #1, whatever its end");
        assertEquals("N/A", ko.medianTimeToRestore(FROM, NOW, "ko").displayValue,
                "the recovery #3 ends is not 2 hours: #1 may have failed before the period, whatever its end");
        assertEquals(1, ok.pendingBuilds());
        assertEquals(1, ko.pendingBuilds());

        checkUpTo(store, DEP, Long.MAX_VALUE, Long.MAX_VALUE);
        assertEquals(13.0 * HOUR, calculator(store).medianTimeToRestore(FROM, NOW, "ok").rawValue,
                "#2 ended after #4, so #4 ended the failure of #1");
        assertEquals(2.0 * HOUR, calculator(store).medianTimeToRestore(FROM, NOW, "ko").rawValue,
                "#1 ended after #3, so #3 ended the failure of #2");
        // the reviewer's assertion: what shows while a build waits is there once all is checked
        assertTrue(restoreRows(store, "ok").containsAll(okWaiting), okWaiting + " while #2 waits");
        assertTrue(restoreRows(store, "ko").containsAll(koWaiting), koWaiting + " while #1 waits");
        store.close();
    }

    private static List<String> restoreRows(MetricsStore store, String job) {
        List<String> rows = new ArrayList<>();
        for (long[] row : calculator(store).forJob(job).restoreTimes(FROM, NOW, Pattern.quote(job))) {
            rows.add(row[0] + ":" + row[1]);
        }
        rows.sort(null);
        return rows;
    }

    // === two seeded data sets, read at several points of the background check ===

    private static final String[] JOBS = {"alpha", "beta-deploy-prod", "gamma", "delta", "eps-inner", "zero-lead", "overlap",
        "neg-lead"};
    /** A job with a build that starts a few hours before each period and runs on into it, past the recoveries there. */
    private static final String ACROSS = "across";
    private static final List<String> READ_JOBS = readJobs();

    private static List<String> readJobs() {
        List<String> jobs = new ArrayList<>(List.of(JOBS));
        jobs.add(ACROSS);
        return jobs;
    }

    private static final String[][] PERIODS = {
        {"2026-11-11", "2026-12-10", "UTC"},
        {"2026-12-01", "2026-12-07", "Asia/Kolkata"},
        {"2026-10-01", "2026-12-10", "UTC"},
        {"2026-11-20", "2026-11-20", "UTC"},
        {"2026-11-25", "2026-12-04", "America/Los_Angeles"},
    };
    private static final double[] STOPS = {0.1, 0.3, 0.5, 0.7, 0.9, 0.97, 1.0};
    private static final Set<String> DEPLOYMENTS = Set.of("SUCCESS", "UNSTABLE", "FAILURE");

    record Stage(String name, String result) {}

    record Build(String job, int number, long start, long duration, String result, String branch, List<Stage> stages,
                 List<Long> commits) {}

    private static final String[] STAGES_B = {"Build", "Test", "Deploy to staging", "Deploy to production", "Deploy to prod-eu",
        "Smoke test"};
    private static final String[] RESULTS_B = {"SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS",
        "FAILURE", "FAILURE", "FAILURE", "UNSTABLE", "ABORTED", "NOT_BUILT"};
    private static final String[] STAGES_C = {"Build", "Deploy to production", "deploy to production", "Deploy to production ",
        "Deploy to prod-eu", "Release to prd", "Deploy to staging", "Smoke test", "Deploy to pre-prod"};
    private static final String[] STAGE_RESULTS_C = {"SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "FAILURE", "FAILURE", "UNSTABLE",
        "ABORTED", "NOT_BUILT"};
    private static final String[] RESULTS_C = {"SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS", "SUCCESS",
        "FAILURE", "FAILURE", "FAILURE", "UNSTABLE", "ABORTED", "ABORTED", "NOT_BUILT"};

    /**
     * About 660 builds of eight jobs from October to December 2026. Set C runs a stage name twice
     * in some builds, ends stage attempts in all five results, and has names that differ only in
     * case or a trailing space.
     */
    static List<Build> dataSet(boolean c) {
        Random r = new Random(c ? 20261213L : 20261212L);
        List<Build> builds = new ArrayList<>();
        for (String job : JOBS) {
            int number = 0;
            for (LocalDate d = LocalDate.of(2026, 10, 1); !d.isAfter(LocalDate.of(2026, 12, 10)); d = d.plusDays(1)) {
                int perDay = r.nextInt(job.equals("delta") || job.equals("alpha") ? 4 : 3);
                for (int k = 0; k < perDay; k++) {
                    number++;
                    long start = d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + (30 + r.nextInt(23 * 60)) * MIN;
                    long dur = (1 + r.nextInt(90)) * MIN;
                    if ("overlap".equals(job) && r.nextInt(4) == 0) {
                        dur = (5 + r.nextInt(20)) * HOUR;
                    }
                    String result = c ? RESULTS_C[r.nextInt(RESULTS_C.length)] : RESULTS_B[r.nextInt(RESULTS_B.length)];
                    if ("delta".equals(job) && d.isAfter(LocalDate.of(2026, 11, 5)) && d.isBefore(LocalDate.of(2026, 11, 14))) {
                        result = "FAILURE";
                    }
                    if (!c && "NOT_BUILT".equals(result)) {
                        dur = 0;
                    }
                    String branch = "gamma".equals(job) ? (r.nextBoolean() ? "main" : "feature-" + r.nextInt(3))
                            : "beta-deploy-prod".equals(job) ? null : (r.nextInt(5) == 0 ? "dev" : "main");
                    List<Stage> stages = new ArrayList<>();
                    if (!"beta-deploy-prod".equals(job)) {
                        int n = r.nextInt(5);
                        for (int s = 0; s < n; s++) {
                            if (c) {
                                String name = STAGES_C[r.nextInt(STAGES_C.length)];
                                int attempts = r.nextInt(4) == 0 ? 2 : 1;
                                for (int a = 0; a < attempts; a++) {
                                    stages.add(new Stage(name, STAGE_RESULTS_C[r.nextInt(STAGE_RESULTS_C.length)]));
                                    r.nextInt(10);
                                }
                            } else {
                                String name = STAGES_B[r.nextInt(STAGES_B.length)];
                                stages.add(new Stage(name, r.nextInt(4) == 0 ? "FAILURE" : "SUCCESS"));
                                r.nextInt(10);
                            }
                        }
                    }
                    List<Long> commits = new ArrayList<>();
                    int nc = r.nextInt(4);
                    for (int i = 0; i < nc; i++) {
                        long ct;
                        if ("zero-lead".equals(job)) {
                            ct = start + dur;
                        } else if ("neg-lead".equals(job)) {
                            ct = r.nextBoolean() ? start + dur + (1 + r.nextInt(120)) * MIN : start - r.nextInt(48 * 60) * MIN;
                        } else if (r.nextInt(12) == 0) {
                            ct = 0;
                        } else {
                            ct = start - r.nextInt(72 * 60) * MIN;
                        }
                        commits.add(ct);
                    }
                    builds.add(new Build(job, number, start, dur, result, branch, stages, commits));
                }
            }
        }
        return builds;
    }

    /**
     * The builds of {@link #ACROSS}: one to three a day from October to December 2026, a third of
     * them failing, and before each period one that starts one to six hours earlier and runs 12
     * to 40 hours, so it ends after recoveries in the period and is recorded after them.
     */
    static List<Build> across(boolean c) {
        Random r = new Random(c ? 20261215L : 20261214L);
        List<Build> builds = new ArrayList<>();
        int number = 0;
        for (LocalDate d = LocalDate.of(2026, 10, 1); !d.isAfter(LocalDate.of(2026, 12, 10)); d = d.plusDays(1)) {
            int perDay = 1 + r.nextInt(3);
            for (int k = 0; k < perDay; k++) {
                number++;
                long start = d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + (30 + r.nextInt(23 * 60)) * MIN;
                String result = r.nextInt(3) == 0 ? "FAILURE" : "SUCCESS";
                builds.add(new Build(ACROSS, number, start, (1 + r.nextInt(90)) * MIN, result, "main",
                        List.of(new Stage(DEP, result)), List.of()));
            }
        }
        for (String[] period : PERIODS) {
            long from = LocalDate.parse(period[0]).atStartOfDay(ZoneId.of(period[2])).toInstant().toEpochMilli();
            number++;
            String result = r.nextBoolean() ? "FAILURE" : "SUCCESS";
            builds.add(new Build(ACROSS, number, from - (1 + r.nextInt(6)) * HOUR, (12 + r.nextInt(29)) * HOUR, result, "main",
                    List.of(new Stage(DEP, result)), List.of()));
        }
        return builds;
    }

    /** The long builds of {@link #ACROSS} recorded last, as an import adds them after the rest. */
    private static List<Build> longOnesLast(List<Build> order) {
        List<Build> out = new ArrayList<>();
        List<Build> late = new ArrayList<>();
        for (Build b : order) {
            (ACROSS.equals(b.job()) && b.duration() >= 12 * HOUR ? late : out).add(b);
        }
        out.addAll(late);
        return out;
    }

    /** As a live controller records builds, as each ends. */
    private static List<Build> asTheyEnd(List<Build> builds) {
        List<Build> order = new ArrayList<>(builds);
        order.sort(Comparator.comparingLong((Build b) -> b.start() + b.duration()).thenComparing(Build::job)
                .thenComparingInt(Build::number));
        return order;
    }

    /** As an import does after live recording began: the newest 60 percent first, then the older builds. */
    private static List<Build> importedLate(List<Build> builds) {
        List<Long> starts = new ArrayList<>(builds.stream().map(Build::start).toList());
        starts.sort(null);
        long cut = starts.get((int) (builds.size() * 0.4));
        List<Build> order = new ArrayList<>(builds);
        order.sort(Comparator.comparing((Build b) -> b.start() < cut).thenComparingLong(b -> b.start() + b.duration())
                .thenComparing(Build::job).thenComparingInt(Build::number));
        return order;
    }

    @Test
    void setBReadAtEachPointOfTheCheckShowsOnlyFiguresItHasOnceAllIsChecked() throws Exception {
        List<Build> builds = dataSet(false);
        assertEquals(659, builds.size());
        builds.addAll(across(false));
        String[] patterns = {DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN, "(?i).*(deploy|smoke).*"};
        Tally tally = new Tally();
        compare("B live", longOnesLast(asTheyEnd(builds)), patterns, tally);
        compare("B import", longOnesLast(importedLate(builds)), patterns, tally);
        tally.check(false);
    }

    @Test
    void setCReadAtEachPointOfTheCheckShowsOnlyFiguresItHasOnceAllIsChecked() throws Exception {
        List<Build> builds = dataSet(true);
        assertEquals(655, builds.size());
        builds.addAll(across(true));
        String[] patterns = {DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN, "(?i).*(deploy|smoke).*", DEP};
        Tally tally = new Tally();
        compare("C live", longOnesLast(asTheyEnd(builds)), patterns, tally);
        compare("C import", longOnesLast(importedLate(builds)), patterns, tally);
        // only here a lead time is left out for a build before the period alone, so the count of those matters
        tally.check(true);
    }

    /** What the comparison found, so a run shows it was not empty. */
    private static final class Tally {
        final List<String> wrong = new ArrayList<>();
        long leadTimes;
        long leftOut;
        long leftOutWithPendingOnlyBefore;
        long restores;
        long restoresLeftOut;
        long restoresLeftOutForABuildBefore;
        long ownEndNotThere;
        long reads;

        void check(boolean leftOutForBuildsBefore) {
            System.out.println("pending figures: " + reads + " reads, " + leadTimes + " lead times shown, " + leftOut
                    + " left out, " + leftOutWithPendingOnlyBefore + " of them counted only before the period, "
                    + restores + " recoveries shown, " + restoresLeftOut + " left out, " + restoresLeftOutForABuildBefore
                    + " of them only since a build before the period counts as ending at its start, where keeping that build's"
                    + " own end shows " + ownEndNotThere + " that are not there once all is checked");
            assertEquals(List.of(), wrong.subList(0, Math.min(20, wrong.size())), wrong.size() + " wrong");
            assertTrue(leftOut > 0, "some lead times were left out while builds were pending");
            assertTrue(restoresLeftOut > 0, "some recoveries were left out while builds were pending");
            assertEquals(0, ownEndNotThere,
                    "keeping a pending build's own end shows no recovery that is not there once all is checked");
            if (leftOutForBuildsBefore) {
                assertTrue(leftOutWithPendingOnlyBefore > 0, "and some of them only for a build before the period");
            }
        }
    }

    private void compare(String label, List<Build> order, String[] patterns, Tally tally) throws Exception {
        Path file = dir.resolve(label.replace(' ', '-') + ".db");
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + file);
        for (Build b : order) {
            List<MetricsStore.StageRow> stages = new ArrayList<>();
            for (Stage s : b.stages()) {
                stages.add(new MetricsStore.StageRow(s.name(), MIN, s.result()));
            }
            List<MetricsStore.CommitRow> commits = new ArrayList<>();
            for (int i = 0; i < b.commits().size(); i++) {
                commits.add(new MetricsStore.CommitRow(b.job() + "-" + b.number() + "-" + i, b.commits().get(i)));
            }
            store.recordBuild(b.job(), b.number(), b.start(), b.duration(), b.result(), "SCM", b.branch(), stages, commits);
        }
        // the ids the store gave, read on a connection of its own
        Map<String, Long> buildIds = new HashMap<>();
        Map<Long, Long> lastStageOf = new HashMap<>();
        long maxStage = 0;
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT id, job_name, build_number FROM builds")) {
                while (rs.next()) {
                    buildIds.put(rs.getString(2) + "#" + rs.getInt(3), rs.getLong(1));
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT id, build_id FROM stages")) {
                while (rs.next()) {
                    lastStageOf.merge(rs.getLong(2), rs.getLong(1), Math::max);
                    maxStage = Math.max(maxStage, rs.getLong(1));
                }
            }
        }
        Set<String> staged = new HashSet<>();
        for (Build b : order) {
            if (!b.stages().isEmpty()) {
                staged.add(b.job());
            }
        }
        for (String pattern : patterns) {
            Pattern regex = Pattern.compile(pattern);
            Map<Long, String> truth = new HashMap<>();
            for (Build b : order) {
                truth.put(buildIds.get(b.job() + "#" + b.number()), deployed(b, regex, staged, true));
            }
            for (double stop : STOPS) {
                long stagesUpTo = stop >= 1 ? Long.MAX_VALUE : (long) (maxStage * stop);
                long buildsUpTo = 0;
                for (Map.Entry<Long, Long> e : lastStageOf.entrySet()) {
                    if (e.getValue() <= stagesUpTo) {
                        buildsUpTo = Math.max(buildsUpTo, e.getKey());
                    }
                }
                if (stop >= 1) {
                    buildsUpTo = Long.MAX_VALUE;
                }
                checkUpTo(store, pattern, stagesUpTo, buildsUpTo);
                Set<String> answeredJobs = new HashSet<>();
                for (Build b : order) {
                    if (buildIds.get(b.job() + "#" + b.number()) <= buildsUpTo) {
                        answeredJobs.add(b.job());
                    }
                }
                Map<Long, String> now = new HashMap<>();
                for (Build b : order) {
                    long id = buildIds.get(b.job() + "#" + b.number());
                    Long last = lastStageOf.get(id);
                    now.put(id, last != null && last > stagesUpTo ? MetricsStore.PENDING
                            : deployed(b, regex, staged, answeredJobs.contains(b.job())));
                }
                for (String[] period : PERIODS) {
                    ZoneId zone = ZoneId.of(period[2]);
                    long from = LocalDate.parse(period[0]).atStartOfDay(zone).toInstant().toEpochMilli();
                    long to = LocalDate.parse(period[1]).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
                    for (String job : READ_JOBS) {
                        String where = label + " " + pattern.substring(0, Math.min(20, pattern.length())) + " at " + stop + " "
                                + period[0] + ".." + period[1] + " " + job;
                        List<Build> ofJob = new ArrayList<>();
                        for (Build b : order) {
                            if (b.job().equals(job)) {
                                ofJob.add(b);
                            }
                        }
                        ofJob.sort(Comparator.comparingLong(Build::start).thenComparingLong(b -> buildIds.get(b.job() + "#" + b.number())));
                        List<String> truthRows = leadTimes(ofJob, truth, buildIds, from, to);
                        List<String> rowsNow = leadTimes(ofJob, now, buildIds, from, to);
                        long[] countsNow = counts(ofJob, now, buildIds, from, to);
                        long[] countsTruth = counts(ofJob, truth, buildIds, from, to);
                        long before = pendingBefore(ofJob, now, buildIds, from, to);
                        long after = pendingAfter(ofJob, now, buildIds, from, to);

                        MetricsStore.LeadTimes read = store.leadTimesOfJob(job, from, to, ".*", ALL, null, pattern);
                        List<String> shown = new ArrayList<>();
                        for (long[] row : read.rows()) {
                            if (row[1] >= 0) {
                                shown.add(row[0] + ":" + row[1]);
                            }
                        }
                        shown.sort(null);
                        long[] counted = store.countStageDeployments(from, to, Pattern.quote(job), ALL, null, pattern);
                        long pending = counted[MetricsStore.PENDING_BUILDS] + read.pendingBefore().getOrDefault(job, 0);
                        DoraCalculator recovery = new DoraCalculator(store, null, Set.of()).countingStagesOf(pattern).forJob(job);
                        List<String> restoresShown = new ArrayList<>();
                        for (long[] row : recovery.restoreTimes(from, to, Pattern.quote(job))) {
                            restoresShown.add(row[0] + ":" + row[1]);
                        }
                        restoresShown.sort(null);
                        List<String> restoresNow = restores(ofJob, now, buildIds, from, to);
                        List<String> restoresTruth = restores(ofJob, truth, buildIds, from, to);
                        List<String> ownEnd = restores(ofJob, now, buildIds, from, to, true);
                        tally.restoresLeftOutForABuildBefore += ownEnd.size() - restoresNow.size();
                        List<String> notThere = new ArrayList<>(ownEnd);
                        for (String row : restoresTruth) {
                            notThere.remove(row);
                        }
                        tally.ownEndNotThere += notThere.size();
                        tally.reads += 3;
                        tally.restores += restoresShown.size();
                        if (!restoresShown.equals(restoresNow)) {
                            tally.wrong.add(where + ": recoveries " + restoresShown + ", the walk gives " + restoresNow);
                        }
                        if (!restoresTruth.containsAll(restoresShown)) {
                            tally.wrong.add(where + ": recoveries " + restoresShown + " are not all there once all is checked, "
                                    + restoresTruth);
                        }
                        if (recovery.pendingBuilds() != countsNow[3] + before + after) {
                            tally.wrong.add(where + ": recovery alone notes " + recovery.pendingBuilds() + " pending, the walk gives "
                                    + countsNow[3] + ", " + before + " before the period and " + after + " after it");
                        }
                        if (pending == 0 && !restoresShown.equals(restoresTruth)) {
                            tally.wrong.add(where + ": nothing pending, yet recoveries " + restoresShown + " are not " + restoresTruth);
                        }
                        tally.restoresLeftOut += restoresTruth.size() - restoresShown.size();
                        tally.leadTimes += shown.size();

                        if (!shown.equals(rowsNow)) {
                            tally.wrong.add(where + ": lead times " + shown + ", the walk gives " + rowsNow);
                        }
                        List<String> extra = new ArrayList<>(shown);
                        for (String row : truthRows) {
                            extra.remove(row);
                        }
                        if (!extra.isEmpty()) {
                            tally.wrong.add(where + ": lead times " + extra + " are not there once all is checked");
                        }
                        if (!java.util.Arrays.equals(counted, countsNow)) {
                            tally.wrong.add(where + ": counts " + java.util.Arrays.toString(counted) + ", the walk gives "
                                    + java.util.Arrays.toString(countsNow));
                        }
                        if (pending != countsNow[3] + before) {
                            tally.wrong.add(where + ": " + pending + " pending, the walk gives " + countsNow[3] + " and "
                                    + before + " before the period");
                        }
                        if (pending == 0 && (!shown.equals(truthRows) || counted[0] != countsTruth[0]
                                || counted[1] != countsTruth[1] || counted[2] != countsTruth[2])) {
                            tally.wrong.add(where + ": nothing pending, yet " + shown + " " + java.util.Arrays.toString(counted)
                                    + " is not " + truthRows + " " + java.util.Arrays.toString(countsTruth));
                        }
                        int left = truthRows.size() - (shown.size() - extra.size());
                        tally.leftOut += left;
                        if (left > 0 && countsNow[3] == 0 && before > 0) {
                            tally.leftOutWithPendingOnlyBefore += left;
                        }
                    }
                }
            }
        }
        store.close();
    }

    /**
     * What build {@code b} deployed by the rule, worked out here apart from the store: the
     * attempts of the stages that match decide, a name failing on every counted attempt fails it,
     * and a build without stages of a job that never ran one goes by its job name.
     */
    private static String deployed(Build b, Pattern regex, Set<String> staged, boolean jobAnswered) {
        Set<String> passed = new HashSet<>();
        Set<String> failed = new HashSet<>();
        boolean matched = false;
        for (Stage s : b.stages()) {
            if (!regex.matcher(s.name()).matches()) {
                continue;
            }
            matched = true;
            if (s.result().equals("SUCCESS") || s.result().equals("UNSTABLE")) {
                passed.add(s.name());
            } else if (s.result().equals("FAILURE")) {
                failed.add(s.name());
            }
        }
        failed.removeAll(passed);
        if (!failed.isEmpty()) {
            return "FAILURE";
        }
        if (!passed.isEmpty()) {
            return b.result().equals("ABORTED") || b.result().equals("NOT_BUILT") ? "SUCCESS" : b.result();
        }
        if (matched || !b.stages().isEmpty() || staged.contains(b.job())) {
            return null;
        }
        if (!jobAnswered) {
            return MetricsStore.PENDING;
        }
        return regex.matcher(b.job()).matches() ? b.result() : null;
    }

    /**
     * The lead times a walk of {@code builds}, in the order they started, gives: the earliest
     * commit since the last successful deployment, and none after a build not checked yet.
     */
    private static List<String> leadTimes(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from,
                                          long to) {
        List<String> rows = new ArrayList<>();
        Long earliest = null;
        boolean unsure = false;
        for (Build b : builds) {
            if (b.start() > to) {
                break;
            }
            for (long commit : b.commits()) {
                if (commit > 0 && (earliest == null || commit < earliest)) {
                    earliest = commit;
                }
            }
            String d = deployed.get(ids.get(b.job() + "#" + b.number()));
            if (MetricsStore.PENDING.equals(d)) {
                unsure = true;
            } else if ("SUCCESS".equals(d)) {
                long lead = earliest == null ? -1 : b.start() + b.duration() - earliest;
                if (!unsure && earliest != null && b.start() >= from && lead >= 0) {
                    rows.add(b.start() + ":" + lead);
                }
                earliest = null;
                unsure = false;
            }
        }
        rows.sort(null);
        return rows;
    }

    /** Successful deployments, deployments, failed deployments and builds not checked yet in the period. */
    private static long[] counts(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from, long to) {
        long[] counts = new long[4];
        for (Build b : builds) {
            if (b.start() < from || b.start() > to) {
                continue;
            }
            String d = deployed.get(ids.get(b.job() + "#" + b.number()));
            counts[0] += "SUCCESS".equals(d) ? 1 : 0;
            counts[1] += d != null && DEPLOYMENTS.contains(d) ? 1 : 0;
            counts[2] += "FAILURE".equals(d) ? 1 : 0;
            counts[3] += MetricsStore.PENDING.equals(d) ? 1 : 0;
        }
        return counts;
    }

    /**
     * The start of the settling successful deployment before the period, worked out by
     * walking the whole history in the order the deployments finished: the last successful
     * deployment before the period that was still the newest finished deployment when it
     * ended. The walk decides it on its own, without the store's query.
     */
    private static long settlingStart(List<Build> builds, Function<Build, String> dep, long from) {
        Comparator<Build> oldestFirst = Comparator.comparingLong(Build::start).thenComparingInt(Build::number);
        List<Build> deployments = new ArrayList<>();
        for (Build b : builds) {
            String d = dep.apply(b);
            if ("SUCCESS".equals(d) || "FAILURE".equals(d)) {
                deployments.add(b);
            }
        }
        deployments.sort(Comparator.comparingLong((Build b) -> b.start() + b.duration()).thenComparing(oldestFirst));
        long since = Long.MIN_VALUE;
        Build newestFinished = null;
        for (Build b : deployments) {
            if ("SUCCESS".equals(dep.apply(b)) && b.start() < from
                    && (newestFinished == null || oldestFirst.compare(b, newestFinished) >= 0)) {
                since = Math.max(since, b.start());
            }
            if (newestFinished == null || oldestFirst.compare(b, newestFinished) > 0) {
                newestFinished = b;
            }
        }
        return since;
    }

    private static List<String> restores(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from,
                                         long to) {
        return restores(builds, deployed, ids, from, to, false);
    }

    /**
     * The recoveries a walk over the whole history of {@code builds} gives over
     * its deployments: from the first failed deployment of a run, one still open as the period
     * starts included, to the end of the next successful one, taken in the order they ended, the
     * newest deciding. A recovery that ends after a build not checked yet, from the settling successful
     * deployment before the period, is left out, since that build may have been either. Such a
     * build before the period counts as ending when the period starts, since it decides the
     * failure still open then, unless {@code ownEnd}, the rule before, which kept its own end.
     */
    private static List<String> restores(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from,
                                         long to, boolean ownEnd) {
        java.util.function.Function<Build, String> dep = b -> deployed.get(ids.get(b.job() + "#" + b.number()));
        java.util.function.Function<Build, Long> end = b -> b.start() + b.duration();
        List<Build> deployments = new ArrayList<>();
        for (Build b : builds) {
            String d = dep.apply(b);
            if (d != null && DEPLOYMENTS.contains(d)) {
                deployments.add(b);
            }
        }
        Long failureStart = null;
        Comparator<Build> oldestFirst = Comparator.comparingLong(Build::start).thenComparingInt(Build::number);
        long horizon = horizon(builds, dep, from, to);
        List<Build> window = new ArrayList<>();
        for (Build b : deployments) {
            if (b.start() <= to || (b.start() <= horizon && end.apply(b) <= horizon)) {
                window.add(b);
            }
        }
        window.sort(Comparator.comparing(end).thenComparing(oldestFirst));
        Build newestFailure = null;
        Build newestSuccess = null;
        List<long[]> rows = new ArrayList<>();
        for (Build b : window) {
            if ("FAILURE".equals(dep.apply(b))) {
                if (newestSuccess != null && oldestFirst.compare(newestSuccess, b) > 0) {
                    continue;
                }
                failureStart = failureStart == null ? b.start() : Math.min(failureStart, b.start());
                if (newestFailure == null || oldestFirst.compare(b, newestFailure) > 0) {
                    newestFailure = b;
                }
            } else if ("SUCCESS".equals(dep.apply(b))) {
                if (newestSuccess == null || oldestFirst.compare(b, newestSuccess) > 0) {
                    newestSuccess = b;
                }
                if (failureStart != null && (newestFailure == null || oldestFirst.compare(b, newestFailure) > 0)) {
                    if (b.start() >= from && b.start() <= to) {
                        rows.add(new long[] {b.start(), end.apply(b), end.apply(b) - failureStart});
                    }
                    failureStart = null;
                    newestFailure = null;
                }
            }
        }
        long since = settlingStart(builds, dep, from);
        long firstPendingEnd = Long.MAX_VALUE;
        for (Build b : builds) {
            if (b.start() >= since && b.start() <= to && MetricsStore.PENDING.equals(dep.apply(b))) {
                firstPendingEnd = Math.min(firstPendingEnd, ownEnd || b.start() >= from ? end.apply(b) : Math.min(end.apply(b), from));
            } else if (b.start() > to && b.start() <= horizon && end.apply(b) <= horizon
                    && MetricsStore.PENDING.equals(dep.apply(b))) {
                firstPendingEnd = Math.min(firstPendingEnd, end.apply(b));
            }
        }
        List<String> kept = new ArrayList<>();
        for (long[] row : rows) {
            if (row[1] < firstPendingEnd) {
                kept.add(row[0] + ":" + row[2]);
            }
        }
        kept.sort(null);
        return kept;
    }

    /**
     * The latest end of a tracked deployment of the period that finishes after it, or
     * {@code Long.MIN_VALUE} when none does: a build after the period that finishes later
     * than that decides nothing in it.
     */
    private static long horizon(List<Build> builds, java.util.function.Function<Build, String> dep, long from, long to) {
        long horizon = Long.MIN_VALUE;
        for (Build b : builds) {
            String d = dep.apply(b);
            long end = b.start() + b.duration();
            if (b.start() >= from && b.start() <= to && end > to
                    && ("SUCCESS".equals(d) || "FAILURE".equals(d) || MetricsStore.PENDING.equals(d))) {
                horizon = Math.max(horizon, end);
            }
        }
        return horizon;
    }

    /**
     * The builds not checked yet after the period that finish no later than its horizon,
     * since one of those can still decide whether a build of the period fixed anything.
     */
    private static long pendingAfter(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from, long to) {
        java.util.function.Function<Build, String> dep = b -> deployed.get(ids.get(b.job() + "#" + b.number()));
        long horizon = horizon(builds, dep, from, to);
        long pending = 0;
        for (Build b : builds) {
            if (b.start() > to && b.start() <= horizon && b.start() + b.duration() <= horizon
                    && MetricsStore.PENDING.equals(dep.apply(b))) {
                pending++;
            }
        }
        return pending;
    }

    /**
     * The builds not checked yet before the period, from the settling successful deployment before it,
     * for a job with a successful deployment in the period, since a lead time could start there.
     */
    private static long pendingBefore(List<Build> builds, Map<Long, String> deployed, Map<String, Long> ids, long from, long to) {
        long since = Long.MIN_VALUE;
        boolean deploysInPeriod = false;
        for (Build b : builds) {
            String d = deployed.get(ids.get(b.job() + "#" + b.number()));
            if ("SUCCESS".equals(d)) {
                if (b.start() >= from && b.start() <= to) {
                    deploysInPeriod = true;
                }
            }
        }
        if (!deploysInPeriod) {
            return 0;
        }
        since = settlingStart(builds, b -> deployed.get(ids.get(b.job() + "#" + b.number())), from);
        long pending = 0;
        for (Build b : builds) {
            if (b.start() >= since && b.start() < from
                    && MetricsStore.PENDING.equals(deployed.get(ids.get(b.job() + "#" + b.number())))) {
                pending++;
            }
        }
        return pending;
    }
}
