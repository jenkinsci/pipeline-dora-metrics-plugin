package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The store's side of Production Stage Pattern: the answers of the background check, the same
 * however it reached them, and the recorded stage names the check of the pattern reads.
 */
class ProductionStageStoreTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final String DEFAULT_PATTERN = "(?i).*deploy.*prod.*";

    @TempDir
    Path dir;

    private final long now = System.currentTimeMillis();

    private String url(String file) {
        return "jdbc:sqlite:" + dir.resolve(file);
    }

    private static MetricsStore.CommitRow commit(String sha, long at) {
        return new MetricsStore.CommitRow(sha, at);
    }

    /** The probe's eleven builds and the cases they leave out, with commits and branches. */
    private void record(MetricsStore store) {
        ProbeBuilds.record(store, now - 3 * HOUR);
        ProbeBuilds.build(store, "team/deploy-prod", 1, now - 2 * HOUR, 30_000, "SUCCESS", null, List.of(commit("f1", now - 5 * HOUR)));
        ProbeBuilds.build(store, "team/app-ci", 1, now - 2 * HOUR, 30_000, "SUCCESS", null, List.of());
        ProbeBuilds.build(store, "app-catch", 1, now - 2 * HOUR, 30_000, "SUCCESS", "main", List.of(commit("k1", now - 9 * HOUR)),
                "Build=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "app-catch", 2, now - HOUR, 30_000, "SUCCESS", "feature", List.of(commit("k2", now - 8 * HOUR)),
                "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "app-aborted", 1, now - 2 * HOUR, 30_000, "ABORTED", "main", List.of(), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "app-aborted", 2, now - HOUR, 30_000, "ABORTED", "main", List.of(), "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "web", 1, now - 40 * DAY, 30_000, "SUCCESS", "main", List.of(commit("w0", now - 41 * DAY)),
                "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "web", 2, now - 20 * DAY, 30_000, "SUCCESS", "main", List.of(commit("w1", now - 21 * DAY)),
                "Build=SUCCESS");
        ProbeBuilds.build(store, "web", 3, now - 2 * DAY, 30_000, "SUCCESS", "main", List.of(commit("w2", now - 3 * DAY)),
                "Smoke test=UNSTABLE", "Deploy to production=SUCCESS");
    }

    /** Everything the store answers for {@code pattern}, as text, once every name is checked against it. */
    private List<String> answers(MetricsStore store, String pattern) {
        ProbeBuilds.classifyNow(store, pattern);
        JobScope all = JobScope.excluding(Set.of());
        List<String> answers = new ArrayList<>();
        long from = now - 30 * DAY;
        answers.add(Arrays.toString(store.countStageDeployments(from, now, ".*", all, null, pattern)));
        answers.add(Arrays.toString(store.countStageDeployments(from, now, "app-.*", JobScope.excluding(Set.of("app-deploy")),
                "main", pattern)));
        answers.add(Arrays.toString(store.countStageDeployments(from, now, ".*", JobScope.only(Set.of("web", "team/deploy-prod")),
                null, pattern)));
        for (String job : new String[] {null, "app-catch", "web"}) {
            StringBuilder deployments = new StringBuilder();
            for (MetricsStore.BuildRecord b : store.stageDeployments(job, from, now, all, pattern)) {
                deployments.append(b.jobName).append('#').append(b.buildNumber).append('=').append(b.result).append(' ');
            }
            answers.add(job + ": " + deployments);
        }
        for (String branch : new String[] {null, "main"}) {
            StringBuilder leads = new StringBuilder();
            for (long[] row : store.leadTimes(from, now, ".*", all, branch, pattern).rows()) {
                leads.append(Arrays.toString(row));
            }
            for (long[] row : store.leadTimesOfJob("web", from, now, "^web$", all, branch, pattern).rows()) {
                leads.append(" web ").append(Arrays.toString(row));
            }
            answers.add("lead " + branch + ": " + leads);
        }
        answers.add(store.checkStageNames(pattern).names.toString());
        return answers;
    }

    @Test
    void theAnswersAreTheSameHoweverTheBackgroundCheckReachedThem() throws Exception {
        MetricsStore store = new MetricsStore(url("same.db"));
        record(store);
        MetricsStore oneRowAtATime = new MetricsStore(url("same.db"));
        oneRowAtATime.classifier.batchSize = 1;

        for (String pattern : new String[] {DEFAULT_PATTERN, "Deploy to production", "Release.*", "(?i).*smoke.*", ".*"}) {
            List<String> first = answers(store, pattern);
            assertEquals(first, answers(store, pattern), "read again, with " + pattern);
            ProbeBuilds.classifyNow(oneRowAtATime, "(?!)");
            assertEquals(first, answers(oneRowAtATime, pattern), "checked one row at a time after a reset, with " + pattern);
            MetricsStore reopened = new MetricsStore(url("same.db"));
            reopened.classifier.stagesLimit = 0;
            reopened.classifier.buildsLimit = 0;
            assertEquals(first, answers(reopened, pattern), "the answers kept in the file, with " + pattern);
            reopened.close();
            if (DEFAULT_PATTERN.equals(pattern)) {
                // three app-deploy, two app-scripted, team/deploy-prod, app-catch#2, web#3 and app-aborted#1,
                // aborted after its deploy stage passed, passed, and two app-deploy-fails, two
                // app-smoke-fails, app-catch#1 and app-aborted#2 failed, and none is pending
                assertEquals("[9, 15, 6, 0]", first.get(0));
                assertEquals("[Deploy to production, Deploy to production-eu, Deploy to production-us]", first.get(first.size() - 1));
            }
        }
        store.close();
        oneRowAtATime.close();
    }

    @Test
    void newStageNamesAreSeenAndNamesNoLongerStoredAreForgotten() throws Exception {
        MetricsStore store = new MetricsStore(url("names.db"));
        ProbeBuilds.build(store, "old", 1, now - 400 * DAY, "SUCCESS", "Deploy to prod-old=SUCCESS");
        ProbeBuilds.build(store, "a", 1, now - HOUR, "SUCCESS", "Deploy to prod-a=SUCCESS");
        assertEquals(List.of("Deploy to prod-a", "Deploy to prod-old"), store.checkStageNames(DEFAULT_PATTERN).names);

        long b = ProbeBuilds.build(store, "b", 1, now - HOUR, "SUCCESS", "Deploy to prod-b=SUCCESS", "Build=SUCCESS");
        assertEquals(List.of("Deploy to prod-a", "Deploy to prod-b", "Deploy to prod-old"), store.checkStageNames(DEFAULT_PATTERN).names);
        assertEquals(List.of("Build"), store.checkStageNames("Build").names);

        try (Connection conn = DriverManager.getConnection(url("names.db"));
             PreparedStatement ps = conn.prepareStatement("DELETE FROM stages WHERE build_id = ?")) {
            ps.setLong(1, b);
            ps.executeUpdate();
        }
        assertEquals(List.of("Deploy to prod-a", "Deploy to prod-old"), store.checkStageNames(DEFAULT_PATTERN).names,
                "the newest stages are gone, so the names are read again");

        store.cleanup(now - 365 * DAY);
        assertEquals(List.of("Deploy to prod-a"), store.checkStageNames(DEFAULT_PATTERN).names,
                "the cleanup removed older stages only, and their names with them");
        store.close();
    }

    @Test
    void theCheckReadsTheNewestStageRowsAndItsNamesAreCapped() throws SQLException {
        MetricsStore store = new MetricsStore(url("many.db"));
        for (int i = 1; i <= 6; i++) {
            ProbeBuilds.build(store, "app", i, now - i * MIN, "SUCCESS", "Deploy to prod-" + i + "=SUCCESS", "Build " + i + "=SUCCESS");
        }
        assertEquals(List.of("Deploy to prod-1", "Deploy to prod-2", "Deploy to prod-3", "Deploy to prod-4", "Deploy to prod-5",
                "Deploy to prod-6"), store.checkStageNames(DEFAULT_PATTERN).names);
        ProbeBuilds.classifyNow(store, DEFAULT_PATTERN);
        assertEquals("[6, 6, 0, 0]", Arrays.toString(store.countStageDeployments(now - DAY, now, ".*", JobScope.excluding(Set.of()),
                null, DEFAULT_PATTERN)));
        // more rows than the check reads: only the newest are read, whatever their names
        try (Connection conn = DriverManager.getConnection(url("many.db"));
             PreparedStatement ps = conn.prepareStatement("INSERT INTO stages (build_id, stage_name, duration_ms, result)"
                     + " SELECT 1, 'Build', 1, 'SUCCESS' FROM (WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n"
                     + " WHERE i < ?) SELECT i FROM n)")) {
            ps.setInt(1, MetricsStore.CHECK_ROWS);
            ps.executeUpdate();
        }
        MetricsStore.StageNameCheck check = store.checkStageNames(DEFAULT_PATTERN);
        assertEquals(List.of(), check.names, "the six deploy stages are older than the newest " + MetricsStore.CHECK_ROWS + " rows");
        assertEquals(List.of("Build"), store.checkStageNames("Build").names);
        store.close();
    }
}
