package io.jenkins.plugins.dorametrics.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Map;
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
            public List<JobStats> getJobStats(long fromMs, long toMs, int limit, String orderBy, JobScope scope) {
                throw new IllegalStateException("job stats failing for a test");
            }

            @Override
            public List<StageStats> getStageStats(long fromMs, long toMs, int limit, String orderBy, JobScope scope) {
                throw new IllegalStateException("stage stats failing for a test");
            }

            @Override
            public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp, JobScope scope) {
                throw new IllegalStateException("builds failing for a test");
            }
        };
    }

    /** A store whose reads of one job's builds throw {@code detail}, a failure that is not the database's. */
    public static MetricsStore withFailingJobReads(Path dir, String detail) {
        return new MetricsStore(url(dir)) {
            @Override
            public List<BuildRecord> getBuilds(String jobName, long fromTimestamp, long toTimestamp) {
                throw new IllegalStateException(detail);
            }
        };
    }

    /** A store whose reads of a whole period at once throw, so only a streamed read can answer. */
    public static MetricsStore withoutWholePeriodReads(Path dir) {
        return new MetricsStore(url(dir)) {
            @Override
            public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp, JobScope scope) {
                throw new IllegalStateException("the export must stream");
            }

            @Override
            public List<BuildRecord> getBuildsFinishedBetween(long afterMs, long untilMs, Set<String> excludedJobs) {
                throw new IllegalStateException("the export must stream");
            }

            @Override
            public Map<Long, List<StageRecord>> getStagesByBuild(Collection<Long> buildIds) {
                throw new IllegalStateException("the export must stream");
            }
        };
    }

    /**
     * A store opened to read no text longer than {@code maxLength}, so reading a row that holds
     * longer text fails for real, with SQLITE_TOOBIG, and the rows before it read fine.
     */
    public static MetricsStore readingTextUpTo(Path dir, int maxLength) {
        return new MetricsStore(url(dir) + "?limit_length=" + maxLength);
    }

    /** {@code store}, its streamed reads taking {@code builds} builds a page. */
    public static MetricsStore pagedBy(MetricsStore store, int builds) {
        store.streamPageSize = builds;
        return store;
    }

    private static String url(Path dir) {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }
}
