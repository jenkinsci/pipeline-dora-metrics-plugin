package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The lead time query searches indexes at every step, so what it reads follows the period and
 * not the size of the store, and the job tab reads only its own job.
 */
class LeadTimePlanTest {

    private static final long DAY = 86_400_000L;
    private static final long MIN = 60_000L;

    @TempDir
    Path dir;

    private List<String> plan(String sql) throws SQLException {
        List<String> lines = new ArrayList<>();
        new MetricsStore("jdbc:sqlite:" + dir.resolve("plan.db")).close();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("plan.db"))) {
            org.sqlite.Function.create(conn, "REGEXP", new org.sqlite.Function() {
                @Override
                protected void xFunc() {
                }
            });
            lines.addAll(plan(conn, sql));
        }
        return lines;
    }

    private static List<String> plan(Connection conn, String sql) throws SQLException {
        List<String> lines = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
            int params = ps.getParameterMetaData().getParameterCount();
            for (int i = 1; i <= params; i++) ps.setNull(i, Types.NULL);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) lines.add(rs.getString(4));
            }
        }
        return lines;
    }

    @Test
    void everyStepSearchesAnIndex() throws SQLException {
        // not an empty allow list: its AND 0 is tested once, before SQLite reads anything
        JobScope[] scopes = {JobScope.excluding(Set.of()), JobScope.excluding(Set.of("x", "y")),
                JobScope.only(Set.of("x", "y"))};
        for (boolean byName : new boolean[] {false, true}) {
            for (boolean filtered : new boolean[] {false, true}) {
                for (JobScope scope : scopes) {
                    for (String branch : new String[] {null, "main"}) {
                        List<String> plan = plan(MetricsStore.leadTimesSql(byName, filtered, scope, branch));
                        String which = "byName=" + byName + " filtered=" + filtered + " scope=" + scope.condition("job_name")
                                + " branch=" + branch + ": " + plan;
                        for (String line : plan) {
                            assertFalse(line.matches("SCAN (builds|b|s|c|commits)\\b.*"), "a whole table is read, " + which);
                            assertFalse(line.contains("idx_builds_result"), which);
                        }
                        assertTrue(plan.contains(byName
                                ? "SEARCH builds USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"
                                : "SEARCH builds USING INDEX idx_builds_timestamp (timestamp>? AND timestamp<?)"), which);
                        assertTrue(plan.contains("SEARCH s USING INDEX idx_builds_job_time (job_name=? AND timestamp<?)"), which);
                        assertTrue(plan.contains("SEARCH b USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"), which);
                        assertTrue(plan.contains("SEARCH c USING COVERING INDEX idx_commits_build_time (build_id=? AND timestamp>?)"), which);
                    }
                }
            }
        }
    }

    @Test
    void theJobTabReadsNoOtherJob() throws SQLException {
        long now = 400 * DAY;
        String url = "jdbc:sqlite:" + dir.resolve("metrics.db");
        MetricsStore writer = new MetricsStore(url);
        try {
            writer.recordBuild("app (v1.2)+", 1, now - 3 * DAY, 10 * MIN, "SUCCESS", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c1", null, now - 4 * DAY)));
        } finally {
            writer.close();
        }
        // another job's build in the period, which reading every job would have to read
        try (Connection conn = DriverManager.getConnection(url);
             PreparedStatement ps = conn.prepareStatement("INSERT INTO builds"
                     + " (job_name, build_number, timestamp, duration_ms, result) VALUES ('other', 1, ?, ?, ?)")) {
            ps.setLong(1, now - 2 * DAY);
            ps.setLong(2, MIN);
            ps.setString(3, "SUCCESS" + "x".repeat(2000));
            ps.executeUpdate();
        }

        MetricsStore store = new MetricsStore(url + "?limit_length=1000");
        try {
            String pattern = "^" + java.util.regex.Pattern.quote("app (v1.2)+") + "$";
            List<long[]> rows = store.leadTimesOfJob("app (v1.2)+", now - 30 * DAY, now, pattern,
                    JobScope.excluding(Set.of()), null);
            assertEquals(LeadTimeStores.key(List.of(new long[] {now - 3 * DAY, DAY + 10 * MIN})), LeadTimeStores.key(rows));
            assertThrows(StoreUnavailableException.class,
                    () -> store.leadTimes(now - 30 * DAY, now, pattern, JobScope.excluding(Set.of()), null),
                    "every job read, so the read fails on the other job's build");
        } finally {
            store.close();
        }
    }
}
