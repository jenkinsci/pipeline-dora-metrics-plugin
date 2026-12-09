package io.jenkins.plugins.dorametrics.store;

import hudson.model.Descriptor;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.export.ExportStorageConfig;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A cloud export stopped before it deletes its snapshot file, as when the controller is killed,
 * leaves the file next to the database. Opening the store removes such files and nothing else.
 */
@WithJenkins
class LeftoverSnapshotsTest {

    private static final long HOUR = 3_600_000L;

    @TempDir
    Path dir;

    /** The temporary directory of this test alone, so files that tests in other JVMs make there never meet its own. */
    @TempDir
    Path tmpdir;

    private String sharedTmpdir;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        sharedTmpdir = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", tmpdir.toString());
        System.setProperty(MetricsStore.DIRECTORY_PROPERTY, dir.toString());
        MetricsStore.setInstance(null);
    }

    @AfterEach
    void tearDown() {
        MetricsStore.setInstance(null);
        System.clearProperty(MetricsStore.DIRECTORY_PROPERTY);
        System.setProperty("java.io.tmpdir", sharedTmpdir);
    }

    /** A file named as an export names its snapshot, part written. */
    private static Path leftover(Path in) throws IOException {
        Path file = Files.createTempFile(in, MetricsExporter.SNAPSHOT_PREFIX, MetricsExporter.SNAPSHOT_SUFFIX);
        Files.writeString(file, "{\n  \"exported_at\": 1,\n  \"total_builds\": 2,\n  \"builds\": ");
        return file;
    }

    @Test
    void openingTheStoreRemovesWhatAStoppedExportLeft() throws Exception {
        MetricsStore.getInstance().insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main");
        MetricsStore.setInstance(null);

        Path first = leftover(dir);
        Path second = leftover(dir);
        // named almost the same, or not directly in the database's directory, so not the store's to remove
        List<Path> kept = new ArrayList<>();
        for (String name : List.of("dora-export-1.json", "dora-export-x1.json.part", "dora-export-.json.part",
                "dora-export-1.json.part.bak", "my-dora-export-1.json.part", "export-1.json", "metrics-notes.txt")) {
            kept.add(Files.writeString(dir.resolve(name), "keep"));
        }
        kept.add(Files.createDirectories(dir.resolve("dora-export-2.json.part")));
        Path below = Files.createDirectories(dir.resolve("below"));
        kept.add(leftover(below));
        Path target = Files.writeString(below.resolve("target"), "keep");
        kept.add(target);
        Path link = dir.resolve("dora-export-3.json.part");
        boolean linked;
        try {
            Files.createSymbolicLink(link, target);
            linked = true;
        } catch (IOException | UnsupportedOperationException e) {
            linked = false;
        }
        Path temporary = leftover(Path.of(System.getProperty("java.io.tmpdir")));
        try {
            MetricsStore store = MetricsStore.getInstance();

            assertFalse(Files.exists(first), first.toString());
            assertFalse(Files.exists(second), second.toString());
            for (Path path : kept) {
                assertTrue(Files.exists(path), path.toString());
            }
            if (linked) {
                assertTrue(Files.isSymbolicLink(link), "a link is not followed or removed");
            }
            assertTrue(Files.exists(temporary), "the shared temporary directory is left alone");
            assertEquals(1, store.getAllBuilds(0, 2000, JobScope.excluding(Set.of())).size());
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    @Test
    void theFileOfAnExportRunningNowIsKept() throws Exception {
        long now = System.currentTimeMillis();
        MetricsStore.getInstance().insertBuild("app", 1, now - 2 * HOUR, 1000, "SUCCESS", "SCM", "main");
        Holding storage = new Holding();
        DoraGlobalConfiguration.get().setExportStorage(storage);
        Path before = leftover(dir);
        earlier = before;

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> export = pool.submit(() -> MetricsExporter.exportFinishedBetween(now - 4 * HOUR, now));
            assertTrue(storage.uploading.await(60, TimeUnit.SECONDS), "the export reached its upload");
            Path running = storage.file;
            assertTrue(Files.exists(running));

            // the store opened again while that export is sending its file
            MetricsStore.setInstance(null);
            MetricsStore.getInstance();
            assertTrue(Files.exists(running), "the running export keeps its file");
            assertFalse(Files.exists(before), "the file left earlier is removed");

            storage.release.countDown();
            assertEquals(1, export.get(60, TimeUnit.SECONDS));
            assertEquals(1, JSONObject.fromObject(storage.body).getInt("total_builds"));
            assertFalse(Files.exists(running), "the export deletes its own file");
        } finally {
            storage.release.countDown();
            pool.shutdownNow();
        }
    }

    /** The file left before the running export started, which is not that export's. */
    private static volatile Path earlier;

    /** A storage type that holds an upload until the test lets it go on. */
    public static class Holding extends ExportStorageConfig {
        final CountDownLatch uploading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        volatile Path file;
        volatile String body;

        @Override public String getStorageType() { return "Holding"; }
        @Override public String getCredentialsId() { return null; }

        @Override
        public void upload(Snapshot data, String fileName) throws IOException, InterruptedException {
            file = running();
            uploading.countDown();
            if (!release.await(60, TimeUnit.SECONDS)) {
                throw new IOException("the test never let the upload go on");
            }
            try (InputStream in = data.open()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }

        /** The snapshot file the export is sending: the one in the database's directory that is still open. */
        private static Path running() throws IOException {
            Path dir = MetricsStore.getInstance().getDatabaseFile().getParentFile().toPath();
            List<Path> files = new ArrayList<>();
            try (DirectoryStream<Path> names = Files.newDirectoryStream(dir,
                    MetricsExporter.SNAPSHOT_PREFIX + "*" + MetricsExporter.SNAPSHOT_SUFFIX)) {
                for (Path name : names) {
                    if (!name.equals(earlier)) {
                        files.add(name);
                    }
                }
            }
            if (files.size() != 1) {
                throw new IOException("expected the one file of the running export: " + files);
            }
            return files.get(0);
        }

        @Override
        public void upload(String data, String fileName) {
            throw new UnsupportedOperationException("a snapshot is sent from its file");
        }

        @TestExtension
        public static class DescriptorImpl extends Descriptor<ExportStorageConfig> {
        }
    }
}
