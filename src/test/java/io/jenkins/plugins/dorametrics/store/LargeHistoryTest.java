package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What keeps the store fast on a long history. */
class LargeHistoryTest {

    private static final String SMILE = "😀";

    @TempDir
    Path dir;

    private String url() {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }

    private List<String> column(String sql) throws Exception {
        List<String> values = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(url());
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) values.add(rs.getString(1));
        }
        return values;
    }

    private List<String> indexes() throws Exception {
        return column("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'builds'");
    }

    @Test
    void theJobAndTimeIndexIsOnANewStoreAndOnAnExistingOneOpenedAgain() throws Exception {
        new MetricsStore(url()).close();
        assertTrue(indexes().contains("idx_builds_job_time"), "a new store");

        // a store written before the index was added
        try (Connection c = DriverManager.getConnection(url()); Statement s = c.createStatement()) {
            s.execute("DROP INDEX idx_builds_job_time");
        }
        assertFalse(indexes().contains("idx_builds_job_time"));
        new MetricsStore(url()).close();
        assertTrue(indexes().contains("idx_builds_job_time"), "an existing store opened again");
    }

    @Test
    void theCommitIndexIsAddedToAStoreFromAnOlderReleaseWhichKeepsWorking() throws Exception {
        MetricsStore store = new MetricsStore(url());
        assertTrue(commitIndexes().contains("idx_commits_build_time"), "a new store");
        long day = 86_400_000L;
        long now = 400 * day;
        try {
            store.recordBuild("app", 1, now - 3 * day, 60_000, "FAILURE", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c1", null, now - 5 * day)));
            store.recordBuild("app", 2, now - 2 * day, 60_000, "SUCCESS", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c2", null, now - 4 * day)));
        } finally {
            store.close();
        }
        // a store as older releases left it
        try (Connection c = DriverManager.getConnection(url()); Statement s = c.createStatement()) {
            s.execute("DROP INDEX IF EXISTS idx_commits_build_time");
        }
        assertFalse(commitIndexes().contains("idx_commits_build_time"));

        store = new MetricsStore(url());
        try {
            assertTrue(commitIndexes().contains("idx_commits_build_time"), "an existing store opened again");
            assertEquals(List.of("ok"), column("PRAGMA integrity_check"));
            assertEquals(2 * day + 60_000 + day, store.avgLeadTimeMs(now - 30 * day, now, ".*"), 0.0);
            assertEquals(LeadTimeStores.key(LeadTimeStores.leadTimes72(url(), now - 30 * day, now, ".*",
                            JobScope.excluding(java.util.Set.of()), null)),
                    LeadTimeStores.key(store.leadTimes(now - 30 * day, now, ".*", java.util.Set.of(), null)),
                    "release 72's own query on the store with the index");
            store.recordBuild("app", 3, now - day, 60_000, "SUCCESS", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c3", null, now - day - 1)));
            assertEquals(List.of("ok"), column("PRAGMA integrity_check"));
            assertEquals(List.of("1"), column("SELECT COUNT(*) FROM commits INDEXED BY idx_commits_build_time"
                    + " WHERE build_id = (SELECT id FROM builds WHERE build_number = 3) AND timestamp > 0"));
        } finally {
            store.close();
        }
    }

    private List<String> commitIndexes() throws Exception {
        return column("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'commits'");
    }

    @Test
    void detachTakesTheJobAndEverythingBelowItAndNothingElse() throws Exception {
        MetricsStore store = new MetricsStore(url());
        try {
            String[] names = {"team", "team/app", "team/app/main", "team/", "team-2", "team.x", "team0",
                    "team0/app", "teamx", "Team/app", "tea", "team" + SMILE, "team" + SMILE + "/app"};
            for (String name : names) {
                store.insertBuild(name, 1, 1000, 10, "SUCCESS", "SCM", "main");
            }
            store.detachDeletedJob("team", 5);
            store.detachDeletedJob("team" + SMILE, 6);
        } finally {
            store.close();
        }
        assertEquals(List.of("Team/app", "tea", "team-2", "team.x", "team0", "team0/app", "teamx"),
                column("SELECT job_name FROM builds WHERE job_name NOT LIKE '%@deleted-%' ORDER BY job_name"));
        assertEquals(List.of("team/@deleted-5", "team/app/main@deleted-5", "team/app@deleted-5", "team@deleted-5",
                        "team" + SMILE + "/app@deleted-6", "team" + SMILE + "@deleted-6"),
                column("SELECT job_name FROM builds WHERE job_name LIKE '%@deleted-%' ORDER BY job_name"));
    }
}
