package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lead time reads the builds its period needs and no others. Builds it must not read are
 * written with a text longer than the store is opened to read, so reading one fails for real.
 */
class LeadTimeReadsTest {

    private static final long DAY = 86_400_000L;
    private static final long MIN = 60_000L;
    private static final int LIMIT = 1000;
    private static final String LONG = "x".repeat(2 * LIMIT);

    @TempDir
    Path dir;

    private final long now = 400 * DAY;
    private String url;

    @BeforeEach
    void setUp() throws SQLException {
        url = "jdbc:sqlite:" + dir.resolve("metrics.db");
        MetricsStore writer = new MetricsStore(url);
        try {
            long failed = writer.recordBuild("app", 1, now - 40 * DAY, MIN, "FAILURE", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c1", null, now - 41 * DAY)));
            long deployed = writer.recordBuild("app", 2, now - 35 * DAY, MIN, "SUCCESS", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c2", null, now - 36 * DAY)));
            writer.recordBuild("app", 3, now - 5 * DAY, MIN, "FAILURE", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c3", null, now - 6 * DAY)));
            writer.recordBuild("app", 4, now - 2 * DAY, 10 * MIN, "SUCCESS", "SCM", "main", List.of(),
                    List.of(new MetricsStore.CommitRow("c4", null, now - 3 * DAY)));
            assertTrue(failed > 0 && deployed > 0);
        } finally {
            writer.close();
        }
        try (Connection conn = DriverManager.getConnection(url);
             PreparedStatement ps = conn.prepareStatement("INSERT INTO builds"
                     + " (job_name, build_number, timestamp, duration_ms, result, trigger_type, branch)"
                     + " VALUES (?, ?, ?, ?, ?, 'SCM', ?)")) {
            // before app's last deployment before the period, and a job that has not run in it
            insert(ps, "app", 0, now - 60 * DAY, "FAILURE" + LONG, "main" + LONG);
            insert(ps, "gone", 1, now - 90 * DAY, "SUCCESS" + LONG, "main" + LONG);
        }
    }

    private static void insert(PreparedStatement ps, String job, int number, long ts, String result, String branch)
            throws SQLException {
        ps.setString(1, job);
        ps.setInt(2, number);
        ps.setLong(3, ts);
        ps.setLong(4, MIN);
        ps.setString(5, result);
        ps.setString(6, branch);
        ps.executeUpdate();
    }

    private MetricsStore reading() {
        return new MetricsStore(url + "?limit_length=" + LIMIT);
    }

    @Test
    void theBuildsOutsideThePeriodAreReallyUnreadable() throws SQLException {
        try (Connection conn = DriverManager.getConnection(url + "?limit_length=" + LIMIT);
             Statement st = conn.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> {
                try (var rs = st.executeQuery("SELECT result FROM builds")) {
                    while (rs.next()) rs.getString(1);
                }
            });
            assertTrue(e.getMessage().contains("SQLITE_TOOBIG"), e.getMessage());
        }
    }

    @Test
    void leadTimeReadsNoBuildBeforeTheLastDeploymentBeforeThePeriod() {
        MetricsStore store = reading();
        try {
            // from the earliest commit since #2, c3, to the end of #4
            long lead = (now - 2 * DAY + 10 * MIN) - (now - 6 * DAY);
            for (String branch : new String[] {null, "main"}) {
                List<long[]> rows = store.leadTimes(now - 30 * DAY, now, ".*", Set.of(), branch);
                assertEquals(LeadTimeStores.key(List.of(new long[] {now - 2 * DAY, lead})), LeadTimeStores.key(rows),
                        "branch pattern " + branch);
                assertEquals(lead, store.avgLeadTimeMs(now - 30 * DAY, now, "app", Set.of(), branch), 0.0);
            }
        } finally {
            store.close();
        }
    }
}
