package io.jenkins.plugins.dorametrics.store;

import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.LogRecorder;
import org.junit.jupiter.api.io.TempDir;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.logging.Level;

class MetricsStoreTest {

    @TempDir
    Path dir;

    private MetricsStore store;

    @BeforeEach
    void setUp() {
        store = TestStores.at(dir);
    }

    @Test
    void insertAndQueryBuild() {
        long now = System.currentTimeMillis();
        long id = store.insertBuild("test-job", 1, now, 5000, "SUCCESS", "USER", "main");
        assertTrue(id > 0, "Build ID should be positive");

        List<MetricsStore.BuildRecord> builds = store.getBuilds("test-job", now - 1000, now + 1000);
        assertEquals(1, builds.size());
        assertEquals("test-job", builds.get(0).jobName);
        assertEquals(1, builds.get(0).buildNumber);
        assertEquals(5000, builds.get(0).durationMs);
        assertEquals("SUCCESS", builds.get(0).result);
        assertEquals("main", builds.get(0).branch);
    }

    @Test
    void insertDuplicateBuildMerges() {
        long now = System.currentTimeMillis();
        store.insertBuild("test-job", 1, now, 5000, "SUCCESS", "USER", "main");
        store.insertBuild("test-job", 1, now, 6000, "FAILURE", "SCM", "develop");

        List<MetricsStore.BuildRecord> builds = store.getBuilds("test-job", now - 1000, now + 1000);
        assertEquals(1, builds.size(), "Duplicate should merge");
    }

    @Test
    void insertAndQueryStages() {
        long now = System.currentTimeMillis();
        long buildId = store.insertBuild("stage-job", 1, now, 10000, "SUCCESS", "USER", null);
        store.insertStage(buildId, "Build", 3000, "SUCCESS");
        store.insertStage(buildId, "Test", 5000, "FAILURE");
        store.insertStage(buildId, "Deploy", 2000, "SUCCESS");

        List<MetricsStore.StageRecord> stages = store.getStages(buildId);
        assertEquals(3, stages.size());
        assertEquals("Build", stages.get(0).stageName);
        assertEquals(3000, stages.get(0).durationMs);
        assertEquals("Test", stages.get(1).stageName);
        assertEquals("FAILURE", stages.get(1).result);
    }

    @Test
    void insertAndQueryCommits() {
        long now = System.currentTimeMillis();
        long commitTime = now - 1800000; // 30 min before
        long buildId = store.insertBuild("commit-job", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertCommit(buildId, "abc123", "dev@test.com", commitTime);
        store.insertCommit(buildId, "def456", "dev@test.com", commitTime - 600000);

        long earliest = store.getEarliestCommitTimestamp(buildId);
        assertEquals(commitTime - 600000, earliest);
    }

    @Test
    void countBuilds() {
        long now = System.currentTimeMillis();
        store.insertBuild("count-job-a", 1, now, 5000, "SUCCESS", "USER", null);
        store.insertBuild("count-job-a", 2, now, 5000, "FAILURE", "USER", null);
        store.insertBuild("count-job-b", 1, now, 5000, "SUCCESS", "USER", null);

        assertEquals(3, store.countTotalBuilds(now - 1000, now + 1000, ".*"));
        assertEquals(2, store.countSuccessfulBuilds(now - 1000, now + 1000, ".*"));
        assertEquals(1, store.countFailedBuilds(now - 1000, now + 1000, ".*"));
    }

    @Test
    void countBuildsWithPattern() {
        long now = System.currentTimeMillis();
        store.insertBuild("prod/api", 1, now, 5000, "SUCCESS", "USER", null);
        store.insertBuild("prod/web", 1, now, 5000, "SUCCESS", "USER", null);
        store.insertBuild("dev/test", 1, now, 5000, "FAILURE", "USER", null);

        assertEquals(2, store.countTotalBuilds(now - 1000, now + 1000, "prod/.*"));
        assertEquals(2, store.countSuccessfulBuilds(now - 1000, now + 1000, "prod/.*"));
        assertEquals(0, store.countFailedBuilds(now - 1000, now + 1000, "prod/.*"));
    }

    @Test
    void countBuildsWithExactPattern() {
        long now = System.currentTimeMillis();
        store.insertBuild("api-gateway", 1, now, 5000, "SUCCESS", "USER", null);
        store.insertBuild("api-gateway", 2, now, 5000, "FAILURE", "USER", null);
        store.insertBuild("other-job", 1, now, 5000, "SUCCESS", "USER", null);

        // Pattern.quote produces ^\Qapi-gateway\E$
        String pattern = "^" + java.util.regex.Pattern.quote("api-gateway") + "$";
        assertEquals(2, store.countTotalBuilds(now - 1000, now + 1000, pattern));
        assertEquals(1, store.countSuccessfulBuilds(now - 1000, now + 1000, pattern));
        assertEquals(1, store.countFailedBuilds(now - 1000, now + 1000, pattern));
    }

    @Test
    void getJobStats() {
        long now = System.currentTimeMillis();
        store.insertBuild("slow-job", 1, now, 30000, "SUCCESS", "USER", null);
        store.insertBuild("slow-job", 2, now, 20000, "SUCCESS", "USER", null);
        store.insertBuild("fast-job", 1, now, 2000, "SUCCESS", "USER", null);

        List<MetricsStore.JobStats> stats = store.getJobStats(now - 1000, now + 1000, 10, "avg_dur DESC");
        assertFalse(stats.isEmpty());
        assertEquals("slow-job", stats.get(0).jobName);
        assertEquals(25000.0, stats.get(0).avgDurationMs, 1.0);
        assertEquals(2, stats.get(0).buildCount);
    }

    @Test
    void getStageStats() {
        long now = System.currentTimeMillis();
        long b1 = store.insertBuild("stage-stats-job", 1, now, 10000, "SUCCESS", "USER", null);
        long b2 = store.insertBuild("stage-stats-job", 2, now, 10000, "SUCCESS", "USER", null);
        store.insertStage(b1, "Build", 3000, "SUCCESS");
        store.insertStage(b1, "Test", 5000, "FAILURE");
        store.insertStage(b2, "Build", 4000, "SUCCESS");
        store.insertStage(b2, "Test", 6000, "SUCCESS");

        List<MetricsStore.StageStats> stats = store.getStageStats(now - 1000, now + 1000, 10, "avg_dur DESC");
        assertEquals(2, stats.size());
        assertEquals("Test", stats.get(0).stageName);
        assertEquals(5500.0, stats.get(0).avgDurationMs, 1.0);
        assertEquals(1, stats.get(0).failureCount);
    }

    @Test
    void getJobStatsRejectsInvalidOrderBy() {
        long now = System.currentTimeMillis();
        List<MetricsStore.JobStats> stats = store.getJobStats(now - 1000, now + 1000, 10, "DROP TABLE builds; --");
        assertTrue(stats.isEmpty(), "Invalid orderBy should return empty list");
    }

    @Test
    void getAllJobNames() {
        long now = System.currentTimeMillis();
        store.insertBuild("alpha-job", 1, now, 5000, "SUCCESS", "USER", null);
        store.insertBuild("beta-job", 1, now, 5000, "SUCCESS", "USER", null);

        List<String> names = store.getAllJobNames();
        assertTrue(names.contains("alpha-job"));
        assertTrue(names.contains("beta-job"));
    }

    @Test
    void cleanup() {
        long now = System.currentTimeMillis();
        long oldTime = now - 400 * 86400000L; // 400 days ago
        store.insertBuild("old-job", 1, oldTime, 5000, "SUCCESS", "USER", null);
        store.insertBuild("new-job", 1, now, 5000, "SUCCESS", "USER", null);

        store.cleanup(now - 365 * 86400000L); // retain last 365 days

        List<MetricsStore.BuildRecord> all = store.getAllBuilds(0, now + 1000);
        boolean hasOld = all.stream().anyMatch(b -> b.jobName.equals("old-job"));
        boolean hasNew = all.stream().anyMatch(b -> b.jobName.equals("new-job"));
        assertFalse(hasOld, "Old build should be cleaned");
        assertTrue(hasNew, "New build should remain");
    }

    @Test
    void renameJob() {
        long now = System.currentTimeMillis();
        store.insertBuild("old-name", 1, now, 5000, "SUCCESS", "USER", "main");
        store.insertBuild("old-name", 2, now, 6000, "FAILURE", "USER", "main");

        store.renameJob("old-name", "new-name");

        List<MetricsStore.BuildRecord> oldBuilds = store.getBuilds("old-name", now - 1000, now + 1000);
        List<MetricsStore.BuildRecord> newBuilds = store.getBuilds("new-name", now - 1000, now + 1000);
        assertTrue(oldBuilds.isEmpty(), "Old name should have no builds");
        assertEquals(2, newBuilds.size(), "New name should have 2 builds");
    }

    @Test
    void avgLeadTimeMs() {
        long now = System.currentTimeMillis();
        long commitTime = now - 1800000; // 30 min before
        long buildId = store.insertBuild("lead-job", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertCommit(buildId, "abc123", "dev@test.com", commitTime);

        double avgLt = store.avgLeadTimeMs(now - 1000, now + 1000, ".*");
        assertTrue(avgLt > 1700000 && avgLt < 1900000, "Lead time should be ~30 min");
    }

    @Test
    void queriesLeaveExcludedJobsOut() {
        long now = System.currentTimeMillis();
        long a = store.insertBuild("keep", 1, now, 1000, "SUCCESS", "SCM", "main");
        store.insertBuild("keep", 2, now, 1000, "FAILURE", "SCM", "main");
        long b = store.insertBuild("drop", 1, now, 5000, "FAILURE", "SCM", "main");
        store.insertBuild("drop-too", 1, now, 5000, "SUCCESS", "SCM", "main");
        store.insertStage(a, "build", 500, "SUCCESS");
        store.insertStage(b, "build", 4000, "FAILURE");
        long from = now - 1000;
        long to = now + 1000;
        Set<String> excluded = Set.of("drop", "drop-too");

        assertEquals(4, store.getAllBuilds(from, to).size());
        assertEquals(2, store.getAllBuilds(from, to, excluded).size());
        assertEquals(4, store.countTotalBuilds(from, to, ".*"));
        assertEquals(2, store.countTotalBuilds(from, to, ".*", excluded));
        assertEquals(1, store.countFailedBuilds(from, to, ".*", excluded));
        assertEquals(1, store.countSuccessfulBuilds(from, to, ".*", excluded));
        // Pattern and exclusion combine.
        assertEquals(1, store.countTotalBuilds(from, to, "drop.*", java.util.Collections.emptySet()) - 1);
        assertEquals(0, store.countTotalBuilds(from, to, "drop.*", excluded));

        List<MetricsStore.JobStats> stats = store.getJobStats(from, to, 10, "avg_dur DESC", excluded);
        assertEquals(1, stats.size());
        assertEquals("keep", stats.get(0).jobName);

        List<MetricsStore.StageStats> stages = store.getStageStats(from, to, 10, "avg_dur DESC", excluded);
        assertEquals(1, stages.size());
        assertEquals(500, stages.get(0).avgDurationMs, 0.001);

        // An empty set changes nothing.
        assertEquals(4, store.getAllBuilds(from, to, java.util.Collections.emptySet()).size());
    }

    @Test
    void avgLeadTimeLeavesExcludedJobsOut() {
        long now = System.currentTimeMillis();
        long keep = store.insertBuild("keep", 1, now, 1000, "SUCCESS", "SCM", "main");
        store.insertCommit(keep, "sha-keep", "dev", now - 60_000);
        long drop = store.insertBuild("drop", 1, now, 1000, "SUCCESS", "SCM", "main");
        store.insertCommit(drop, "sha-drop", "dev", now - 3_600_000);
        long from = now - 1000, to = now + 1000;
        Set<String> excluded = Set.of("drop");

        assertTrue(store.avgLeadTimeMs(from, to, ".*", excluded) < store.avgLeadTimeMs(from, to, ".*"),
                "the retired job drags the unfiltered average up");
        assertEquals(61_000, store.avgLeadTimeMs(from, to, ".*", excluded), 3000);
        // A glob and an exclusion in the same query: both sets of binds must line up.
        assertEquals(61_000, store.avgLeadTimeMs(from, to, "keep.*", excluded), 3000);
    }

    @Test
    void statsExcludeBeforeApplyingLimit() {
        long now = System.currentTimeMillis();
        store.insertBuild("slow", 1, now, 30000, "SUCCESS", "USER", null);
        store.insertBuild("medium", 1, now, 20000, "SUCCESS", "USER", null);
        store.insertBuild("fast", 1, now, 10000, "SUCCESS", "USER", null);

        // Excluding in SQL keeps a full page; filtering the rows afterwards would return one.
        List<MetricsStore.JobStats> stats =
                store.getJobStats(now - 1000, now + 1000, 2, "avg_dur DESC", Set.of("slow"));
        assertEquals(2, stats.size());
        assertEquals("medium", stats.get(0).jobName);
        assertEquals("fast", stats.get(1).jobName);
    }

    @Test
    void unusableExcludedNamesAreIgnored() {
        long now = System.currentTimeMillis();
        store.insertBuild("only", 1, now, 1000, "SUCCESS", "USER", null);
        long from = now - 1000, to = now + 1000;

        // NOT IN (NULL) is NULL for every row, so a null entry must never reach the query.
        Set<String> withNull = new HashSet<>(Arrays.asList("nonexistent", null, ""));
        assertEquals(1, store.countTotalBuilds(from, to, ".*", withNull));
        assertEquals(1, store.getAllBuilds(from, to, withNull).size());
        assertEquals(1, store.getJobStats(from, to, 10, "avg_dur DESC", withNull).size());

        // ...and a real name alongside an unusable one still excludes that job.
        assertEquals(0, store.countTotalBuilds(from, to, ".*",
                new HashSet<>(Arrays.asList("only", null))));
    }

    @Test
    void cleanupLogsDeletedCountOnlyWhenBuildsDeleted() {
        long now = System.currentTimeMillis();
        long cutoff = now - 365 * 86400000L;
        long oldTime = now - 400 * 86400000L;

        store.insertBuild("recent-job", 1, now, 1000, "SUCCESS", "USER", null);

        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.INFO).capture(10)) {
            store.cleanup(cutoff);
            assertTrue(logs.getMessages().stream().noneMatch(m -> m.contains("deleted ")), logs.getMessages().toString());

            store.insertBuild("old-job-1", 1, oldTime, 1000, "SUCCESS", "USER", null);
            store.insertBuild("old-job-2", 2, oldTime - 1000, 1000, "SUCCESS", "USER", null);

            store.cleanup(cutoff);
            assertTrue(
                logs.getMessages().stream().anyMatch(m -> m.contains("deleted 2 builds older than Data Retention")),
                logs.getMessages().toString()
            );
        }
    }
}
