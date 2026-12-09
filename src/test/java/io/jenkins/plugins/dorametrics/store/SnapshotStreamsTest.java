package io.jenkins.plugins.dorametrics.store;

import hudson.model.Descriptor;
import hudson.model.TaskListener;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.export.ExportStorageConfig;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static io.jenkins.plugins.dorametrics.util.JsonValues.orNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The cloud export sends, byte for byte, the snapshot that building the whole window in memory
 * gives, without reading the window into memory, and sends nothing when it cannot read all of it.
 */
@WithJenkins
class SnapshotStreamsTest {

    private static final long HOUR = 3_600_000L;

    private JenkinsRule j;
    private DoraGlobalConfiguration config;
    private Recording storage;
    private long now;

    @TempDir
    Path dir;

    /** The temporary directory of this test alone, so exports in other test JVMs never show in its checks. */
    @TempDir
    Path tmpdir;

    private String sharedTmpdir;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        // a store opened without a file writes its snapshot to java.io.tmpdir, read on every export
        sharedTmpdir = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", tmpdir.toString());
        j = rule;
        config = DoraGlobalConfiguration.get();
        storage = new Recording();
        config.setExportStorage(storage);
        config.setExportEnabled(true);
        config.setExportIntervalHours(24);
        now = System.currentTimeMillis();
    }

    @AfterEach
    void tearDown() {
        System.setProperty("java.io.tmpdir", sharedTmpdir);
    }

    /** A storage type of another plugin, which knows only the upload of a snapshot as text. */
    public static class Recording extends ExportStorageConfig {
        final List<String> names = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();

        @Override public String getStorageType() { return "Recording"; }
        @Override public String getCredentialsId() { return null; }

        @Override
        public void upload(String data, String fileName) {
            names.add(fileName);
            bodies.add(data);
        }

        @TestExtension
        public static class DescriptorImpl extends Descriptor<ExportStorageConfig> {
        }
    }

    /** What release 72 sent: the window read into a list, its stages into a map, then one tree printed whole. */
    private static String snapshot72(List<BuildRecord> builds, MetricsStore store, long timestamp) {
        JSONObject snapshot = new JSONObject();
        snapshot.put("exported_at", timestamp);
        snapshot.put("total_builds", builds.size());

        JSONArray buildsArr = new JSONArray();
        Map<Long, List<MetricsStore.StageRecord>> stagesByBuild = store.getStagesByBuild(
                builds.stream().map(b -> b.id).collect(java.util.stream.Collectors.toList()));
        for (BuildRecord b : builds) {
            JSONObject bj = new JSONObject();
            bj.put("job", b.jobName);
            bj.put("build", b.buildNumber);
            bj.put("timestamp", b.timestamp);
            bj.put("duration_ms", b.durationMs);
            bj.put("result", b.result);
            bj.put("trigger", orNull(b.triggerType));
            bj.put("branch", orNull(b.branch));

            JSONArray stagesArr = new JSONArray();
            for (MetricsStore.StageRecord s : stagesByBuild.getOrDefault(b.id, java.util.Collections.emptyList())) {
                JSONObject sj = new JSONObject();
                sj.put("name", s.stageName);
                sj.put("duration_ms", s.durationMs);
                sj.put("result", s.result);
                stagesArr.add(sj);
            }
            bj.put("stages", stagesArr);
            buildsArr.add(bj);
        }
        snapshot.put("builds", buildsArr);
        return snapshot.toString(2);
    }

    private static void runTask() throws Exception {
        java.lang.reflect.Method execute = MetricsExportTask.class.getDeclaredMethod("execute", TaskListener.class);
        execute.setAccessible(true);
        execute.invoke(new MetricsExportTask(), TaskListener.NULL);
    }

    private static Set<String> exportFiles(File directory) {
        Set<String> names = new TreeSet<>();
        String[] files = directory.list((d, name) -> name.startsWith("export-") || name.startsWith("dora-export-"));
        if (files != null) {
            names.addAll(List.of(files));
        }
        return names;
    }

    @Test
    void everyWindowIsSentAsTheBytesTheWholeSnapshotGave() throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        ExportData.seed(store, new Random(67), 700, now - 30 * 24 * HOUR, now - HOUR);
        // three builds that finish before all others, one at a time, for windows of exactly one, two and three
        String[] first = {"q\"uote", "é😀/main", "x,y;\"z\""};
        for (int i = 0; i < first.length; i++) {
            long id = store.insertBuild(first[i], 9001 + i, now - (45 - i) * 24 * HOUR, 1000,
                    i == 1 ? "FAILURE" : "SUCCESS", i == 2 ? null : "SCM", i == 0 ? null : "main");
            for (int stage = 0; stage < i; stage++) {
                store.insertStage(id, "stage \"" + stage + "\"", 100 + stage, "SUCCESS");
            }
        }
        config.setExcludedJobPattern("a,b|semi;colon");

        // windows that end at the 1st, 2nd, 3rd, 4th, 10th and 50th finish time and at now, and an empty one
        List<Long> finishes = store.getBuildsFinishedBetween(0, Long.MAX_VALUE, Set.of()).stream()
                .map(b -> b.timestamp + b.durationMs).distinct().sorted().toList();
        long after = finishes.get(0) - 1;
        long[] untils = {after, finishes.get(0), finishes.get(1), finishes.get(2), finishes.get(3), finishes.get(9),
                finishes.get(49), now};
        Set<Integer> sizes = new TreeSet<>();
        // read whole, and a few builds at a time, so pages end inside runs of builds sharing a start time
        for (int pageSize : new int[] {store.streamPageSize, 7}) {
            store.streamPageSize = pageSize;
            for (long until : untils) {
                List<BuildRecord> builds = store.getBuildsFinishedBetween(after, until,
                        JobVisibility.excludedForEveryone(config, store));
                int sent = storage.bodies.size();
                assertEquals(builds.size(), MetricsExporter.exportFinishedBetween(after, until));
                if (builds.isEmpty()) {
                    assertEquals(sent, storage.bodies.size(), "an empty window sends nothing");
                    continue;
                }
                assertEquals(sent + 1, storage.bodies.size());
                assertEquals(snapshot72(builds, store, until), storage.bodies.get(sent),
                        "window ending " + until + ", pages of " + pageSize);
                assertEquals(MetricsExporter.fileName(until), storage.names.get(sent));
                sizes.add(builds.size());
            }
        }
        assertTrue(sizes.containsAll(Set.of(1, 2, 3)) && sizes.stream().anyMatch(n -> n > 300), sizes.toString());
        assertEquals(Set.of(), exportFiles(store.getDatabaseFile().getParentFile()), "nothing left next to the database");
    }

    @Test
    void theSnapshotIsSentWithoutReadingTheWindowIntoMemory() throws Exception {
        MetricsStore writer = TestStores.at(dir);
        long id = writer.insertBuild("app", 1, now - 3 * HOUR, 1000, "SUCCESS", "SCM", "main");
        writer.insertStage(id, "build", 500, "SUCCESS");
        writer.insertBuild("app", 2, now - 2 * HOUR, 1000, "FAILURE", "SCM", "main");
        writer.close();
        MetricsStore.setInstance(TestStores.withoutWholePeriodReads(dir));

        assertEquals(2, MetricsExporter.exportFinishedBetween(now - 4 * HOUR, now));
        JSONObject sent = JSONObject.fromObject(storage.bodies.get(0));
        assertEquals(2, sent.getInt("total_builds"));
        assertEquals("build", sent.getJSONArray("builds").getJSONObject(0).getJSONArray("stages")
                .getJSONObject(0).getString("name"));
    }

    @Test
    void aWindowThatCannotBeReadIsNeitherSentNorTakenForSent() throws Exception {
        MetricsStore writer = TestStores.at(dir);
        for (int i = 1; i <= 5; i++) {
            writer.insertBuild("app", i, now - (10 - i) * HOUR, 1000, "SUCCESS", "SCM", i == 4 ? "b".repeat(2000) : "main");
        }
        writer.close();
        MetricsStore.setInstance(TestStores.readingTextUpTo(dir, 1000));
        Set<String> temporary = exportFiles(new File(System.getProperty("java.io.tmpdir")));

        LogRecorder logs = new LogRecorder().record(MetricsExportTask.class, Level.WARNING).capture(10);
        runTask();
        // the store logs the cause once for the outage, so the export says what it skipped in one line
        List<LogRecord> records = logs.getRecords();
        assertEquals(1, records.size(), records.toString());
        assertEquals("DORA metrics export could not read the database, it will be tried again within the hour",
                records.get(0).getMessage());
        assertNull(records.get(0).getThrown());
        logs.close();
        assertEquals(List.of(), storage.bodies, "nothing is sent");
        assertEquals(0, MetricsExportTask.lastSuccess(), "the window is not taken for sent");
        assertEquals(temporary, exportFiles(new File(System.getProperty("java.io.tmpdir"))), "nothing left behind");

        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement statement = conn.createStatement()) {
            statement.execute("UPDATE builds SET branch = 'main' WHERE build_number = 4");
        }
        runTask();
        assertEquals(1, storage.bodies.size(), "the next run sends the whole window");
        assertEquals(5, JSONObject.fromObject(storage.bodies.get(0)).getInt("total_builds"));
        assertTrue(MetricsExportTask.lastSuccess() > 0);
    }
}
