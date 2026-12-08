package io.jenkins.plugins.dorametrics.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;

/** Stores on a database file of their own, for tests outside this package. */
public final class TestStores {

    private TestStores() {}

    public static MetricsStore at(Path dir) {
        return new MetricsStore(url(dir));
    }

    /** A store whose builds table is gone, so every write to it fails. */
    public static MetricsStore withoutBuildsTable(Path dir) throws SQLException {
        MetricsStore store = at(dir);
        try (Connection conn = DriverManager.getConnection(url(dir));
             Statement statement = conn.createStatement()) {
            statement.execute("DROP TABLE builds");
        }
        return store;
    }

    /** A store whose ranking queries throw. */
    public static MetricsStore withFailingRankings(Path dir) {
        return new MetricsStore(url(dir)) {
            @Override
            public List<JobStats> getJobStats(long fromMs, long toMs, int limit, String orderBy, Set<String> excludedJobs) {
                throw new IllegalStateException("job stats failing for a test");
            }

            @Override
            public List<StageStats> getStageStats(long fromMs, long toMs, int limit, String orderBy, Set<String> excludedJobs) {
                throw new IllegalStateException("stage stats failing for a test");
            }

            @Override
            public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp, Set<String> excludedJobs) {
                throw new IllegalStateException("builds failing for a test");
            }
        };
    }

    private static String url(Path dir) {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }
}
