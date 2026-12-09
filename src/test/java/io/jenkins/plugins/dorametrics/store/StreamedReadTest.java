package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A streamed read gives the builds the list reads give, in their order, in pages that are each
 * read only once the page before has been handed over. The count is of the same moment as the
 * first page, and a build recorded while it runs is in neither the count nor the rows.
 */
class StreamedReadTest {

    private static final long HOUR = 3_600_000L;

    private MetricsStore store;
    private long now;
    private int late;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        store = new MetricsStore("jdbc:sqlite:" + dir.resolve("metrics.db"));
        now = System.currentTimeMillis();
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private static String key(MetricsStore.BuildRecord b) {
        return b.id + " " + b.jobName + " #" + b.buildNumber + " " + b.timestamp;
    }

    /** Collects what a streamed read hands over, recording another build once it has started. */
    private final class Collect implements MetricsStore.BuildSink {
        long total;
        final List<String> builds = new ArrayList<>();
        final List<String> stages = new ArrayList<>();

        @Override
        public void start(long total) {
            this.total = total;
            store.insertBuild("late", ++late, now - 2 * HOUR, 1000, "SUCCESS", "SCM", "main");
        }

        @Override
        public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
            builds.add(key(build));
            for (MetricsStore.StageRecord s : stages) {
                this.stages.add(s.id + " " + s.buildId + " " + s.stageName);
            }
        }
    }

    @Test
    void theCountIsTheBuildsThatFollowEvenWhenOneIsRecordedMeanwhile() throws Exception {
        for (int i = 1; i <= 20; i++) {
            long id = store.insertBuild(i % 3 == 0 ? "b" : "a", i, now - (i % 7) * HOUR, i * 1000L, "SUCCESS", "SCM", "main");
            for (int s = 0; s < i % 3; s++) {
                store.insertStage(id, "stage-" + s, 100, "SUCCESS");
            }
        }
        for (int pageSize : new int[] {1000, 3, 1}) {
            store.streamPageSize = pageSize;
            List<String> listed = new ArrayList<>();
            for (MetricsStore.BuildRecord b : store.getAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of("b")))) {
                listed.add(key(b));
            }
            Collect all = new Collect();
            store.streamAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of("b")), true, all);
            assertEquals(listed, all.builds, "the list's builds, in its order, pages of " + pageSize);
            assertEquals(listed.size(), all.total);
            assertTrue(store.getAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of())).stream()
                    .anyMatch(b -> b.jobName.equals("late") && b.buildNumber == late), "the build recorded meanwhile was written");

            List<String> finished = new ArrayList<>();
            List<String> stages = new ArrayList<>();
            List<MetricsStore.BuildRecord> listedFinished = store.getBuildsFinishedBetween(now - 10 * HOUR, now, Set.of("a"));
            for (MetricsStore.BuildRecord b : listedFinished) {
                finished.add(key(b));
            }
            store.getStagesByBuild(listedFinished.stream().map(b -> b.id).toList()).values().stream()
                    .flatMap(List::stream).sorted((x, y) -> Long.compare(x.id, y.id))
                    .forEach(s -> stages.add(s.id + " " + s.buildId + " " + s.stageName));
            Collect cloud = new Collect();
            store.streamBuildsFinishedBetween(now - 10 * HOUR, now, Set.of("a"), cloud);
            assertEquals(finished, cloud.builds, "pages of " + pageSize);
            assertEquals(finished.size(), cloud.total);
            assertEquals(stages, cloud.stages.stream().sorted((x, y) -> Long.compare(Long.parseLong(x.split(" ")[0]),
                    Long.parseLong(y.split(" ")[0]))).toList());
        }
    }

    @Test
    void pagesGiveTheBuildsAndStagesOfTheListReadsInTheirOrder() throws Exception {
        // start times shared by three builds each, so pages end inside a run of equal start times
        ExportData.seed(store, new java.util.Random(67), 200, now - 9 * HOUR, now - HOUR);
        JobScope scope = JobScope.excluding(Set.of("a,b", "semi;colon"));
        List<String> listed = new ArrayList<>();
        for (MetricsStore.BuildRecord b : store.getAllBuilds(0, now, scope)) {
            listed.add(key(b));
        }
        List<MetricsStore.BuildRecord> finishedBuilds = store.getBuildsFinishedBetween(0, now, Set.of("a,b", "semi;colon"));
        java.util.Map<Long, List<MetricsStore.StageRecord>> stagesByBuild =
                store.getStagesByBuild(finishedBuilds.stream().map(b -> b.id).toList());
        List<String> finished = new ArrayList<>();
        for (MetricsStore.BuildRecord b : finishedBuilds) {
            StringBuilder line = new StringBuilder(key(b));
            for (MetricsStore.StageRecord s : stagesByBuild.getOrDefault(b.id, List.of())) {
                line.append(" | ").append(s.id).append(' ').append(s.stageName);
            }
            finished.add(line.toString());
        }
        assertTrue(listed.size() > 150 && finished.size() > 150, listed.size() + " " + finished.size());
        for (int pageSize : new int[] {1, 2, 3, 7, 1000}) {
            store.streamPageSize = pageSize;
            List<String> all = new ArrayList<>();
            long[] total = {0};
            store.streamAllBuilds(0, now, scope, true, sink(total, all, false));
            assertEquals(listed, all, "pages of " + pageSize);
            assertEquals(listed.size(), total[0]);
            List<String> cloud = new ArrayList<>();
            store.streamBuildsFinishedBetween(0, now, Set.of("a,b", "semi;colon"), sink(total, cloud, true));
            assertEquals(finished, cloud, "pages of " + pageSize);
            assertEquals(finished.size(), total[0]);
        }
    }

    private static MetricsStore.BuildSink sink(long[] total, List<String> lines, boolean withStages) {
        return new MetricsStore.BuildSink() {
            @Override
            public void start(long count) {
                total[0] = count;
            }

            @Override
            public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
                StringBuilder line = new StringBuilder(key(build));
                if (withStages) {
                    for (MetricsStore.StageRecord s : stages) {
                        line.append(" | ").append(s.id).append(' ').append(s.stageName);
                    }
                }
                lines.add(line.toString());
            }
        };
    }

    /**
     * While the sink has a page, no read is open: a checkpoint can reset the log, and what is
     * written then shows in the pages read after it. Each page is read only once the one before
     * was handed over, so the read never holds more than one page. Builds recorded meanwhile
     * are left out, wherever they would sort.
     */
    @Test
    void eachPageIsReadOnlyOnceThePageBeforeItWasHandedOver() throws Exception {
        for (int i = 1; i <= 45; i++) {
            long id = store.insertBuild("app", i, now - 5 * HOUR + i * 60_000L, 1000, "SUCCESS", "SCM", "main");
            store.insertStage(id, "stage-" + i, 100, "SUCCESS");
        }
        store.streamPageSize = 10;
        for (boolean cloud : new boolean[] {false, true}) {
            List<String> triggers = new ArrayList<>();
            List<Long> busy = new ArrayList<>();
            int[] handed = {0};
            MetricsStore.BuildSink sink = new MetricsStore.BuildSink() {
                @Override
                public void start(long total) {
                    assertEquals(45, total);
                }

                @Override
                public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) throws IOException {
                    triggers.add(build.triggerType);
                    handed[0]++;
                    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
                         Statement statement = conn.createStatement()) {
                        statement.execute("PRAGMA busy_timeout=500");
                        statement.executeUpdate("UPDATE builds SET trigger_type = 'after " + handed[0] + "'");
                        try (ResultSet checkpoint = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                            checkpoint.next();
                            busy.add(checkpoint.getLong(1));
                        }
                    } catch (SQLException e) {
                        throw new IOException(e);
                    }
                    // a build recorded now, starting between those still to come
                    store.insertBuild(cloud ? "new-cloud" : "new-all", handed[0], build.timestamp + 1, 1000, "SUCCESS", "SCM", "main");
                }
            };
            if (cloud) {
                store.streamBuildsFinishedBetween(0, now, Set.of("new-all"), sink);
            } else {
                store.streamAllBuilds(0, now, JobScope.excluding(Set.of()), true, sink);
            }
            List<String> expected = new ArrayList<>();
            String before = cloud ? "after 45" : "SCM";
            for (int i = 0; i < 45; i++) {
                expected.add(i < 10 ? before : "after " + (i / 10) * 10);
            }
            assertEquals(expected, triggers, cloud ? "cloud" : "all builds");
            assertEquals(java.util.Collections.nCopies(45, 0L), busy, "no read open while the sink has a build");
        }
    }

    @Test
    void aReadThatFailsThrows() throws Exception {
        store.insertBuild("app", 1, now - 3 * HOUR, 1000, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 2, now - 2 * HOUR, 1000, "SUCCESS", "SCM", "b".repeat(2000));
        store.close();
        store = new MetricsStore("jdbc:sqlite:" + dir.resolve("metrics.db") + "?limit_length=1000");
        store.streamPageSize = 1;
        List<String> read = new ArrayList<>();
        MetricsStore.BuildSink sink = new MetricsStore.BuildSink() {
            @Override
            public void start(long total) {
                read.add("total " + total);
            }

            @Override
            public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
                read.add("#" + build.buildNumber);
            }
        };
        StoreUnavailableException e = assertThrows(StoreUnavailableException.class,
                () -> store.streamAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of()), true, sink));
        assertInstanceOf(SQLException.class, e.getCause());
        assertEquals(List.of("total 2", "#1"), read);
        read.clear();
        e = assertThrows(StoreUnavailableException.class,
                () -> store.streamBuildsFinishedBetween(now - 10 * HOUR, now, Set.of(), sink));
        assertInstanceOf(SQLException.class, e.getCause());
        assertEquals(List.of("total 2", "#1"), read);

        // a first page that cannot be read hands over nothing, not even the start
        store.streamPageSize = 2;
        read.clear();
        e = assertThrows(StoreUnavailableException.class,
                () -> store.streamAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of()), true, sink));
        assertInstanceOf(SQLException.class, e.getCause());
        e = assertThrows(StoreUnavailableException.class,
                () -> store.streamBuildsFinishedBetween(now - 10 * HOUR, now, Set.of(), sink));
        assertInstanceOf(SQLException.class, e.getCause());
        assertEquals(List.of(), read);
    }

    @Test
    void aSinkThatFailsStopsTheRead() throws Exception {
        store.insertBuild("app", 1, now - 3 * HOUR, 1000, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 2, now - 2 * HOUR, 1000, "SUCCESS", "SCM", "main");
        int[] calls = {0};
        assertThrows(IOException.class, () -> store.streamAllBuilds(now - 10 * HOUR, now, JobScope.excluding(Set.of()), false,
                new MetricsStore.BuildSink() {
                    @Override
                    public void start(long total) {
                        assertEquals(-1, total, "not counted");
                    }

                    @Override
                    public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) throws IOException {
                        calls[0]++;
                        throw new IOException("client went away");
                    }
                }));
        assertEquals(1, calls[0]);
        store.insertBuild("app", 3, now - HOUR, 1000, "SUCCESS", "SCM", "main");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement statement = conn.createStatement();
             ResultSet busy = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            busy.next();
            assertEquals(0, busy.getInt(1), "no read is left open to hold the log");
        }
    }
}
