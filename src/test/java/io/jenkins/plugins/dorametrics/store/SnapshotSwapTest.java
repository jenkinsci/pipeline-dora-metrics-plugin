package io.jenkins.plugins.dorametrics.store;

import com.sun.net.httpserver.HttpServer;
import hudson.model.Descriptor;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.export.ExportStorageConfig;
import io.jenkins.plugins.dorametrics.export.HttpExportConfig;
import io.jenkins.plugins.dorametrics.export.S3ExportConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Someone who can write the database's directory puts a link to another file in place of the
 * snapshot's name after it was written and before it is sent. The export still sends the
 * snapshot it wrote, never what the link points at, and removes only the link.
 */
@WithJenkins
class SnapshotSwapTest {

    private static final long HOUR = 3_600_000L;
    private static final String SECRET = "only Jenkins may read this\n";

    @TempDir
    Path dir;

    @TempDir
    Path elsewhere;

    private HttpServer server;
    private final List<byte[]> bodies = new ArrayList<>();
    private final List<String> hashes = new ArrayList<>();
    private Path secret;
    private long now;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        System.setProperty(MetricsStore.DIRECTORY_PROPERTY, dir.toString());
        MetricsStore.setInstance(null);
        secret = Files.writeString(elsewhere.resolve("master.key"), SECRET);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            synchronized (bodies) {
                bodies.add(body);
                hashes.add(ex.getRequestHeaders().getFirst("x-amz-content-sha256"));
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        now = System.currentTimeMillis();
        MetricsStore store = MetricsStore.getInstance();
        for (int i = 1; i <= 300; i++) {
            long id = store.insertBuild("app", i, now - 5 * HOUR + i * 1000L, 1000, "SUCCESS", "SCM", "main");
            store.insertStage(id, "build", 500, "SUCCESS");
        }
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        MetricsStore.setInstance(null);
        System.clearProperty(MetricsStore.DIRECTORY_PROPERTY);
    }

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** What the export of the window has to send. */
    private byte[] snapshot() {
        MetricsStore store = MetricsStore.getInstance();
        List<MetricsStore.BuildRecord> builds = store.getBuildsFinishedBetween(0, now,
                JobVisibility.excludedForEveryone(DoraGlobalConfiguration.get(), store));
        assertEquals(300, builds.size());
        return MetricsExporter.buildSnapshot(builds, store, now).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void anHttpExportSendsTheSnapshotItWroteNotTheFileItsNameNowLinksTo() throws Exception {
        HttpExportConfig http = new HttpExportConfig();
        http.setUrl(endpoint() + "/snapshots");
        assertSwapChangesNothing(http);
    }

    @Test
    void anS3ExportSignsAndSendsTheSnapshotItWroteNotTheFileItsNameNowLinksTo() throws Exception {
        S3ExportConfig s3 = new S3ExportConfig();
        s3.setEndpoint(endpoint());
        s3.setBucket("dora");
        assertSwapChangesNothing(s3);
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bodies.get(0))), hashes.get(0),
                "signed with the hash of what was sent");
    }

    private void assertSwapChangesNothing(ExportStorageConfig real) throws Exception {
        byte[] expected = snapshot();
        Swapping swapping = new Swapping();
        swapping.real = real;
        swapping.secret = secret;
        DoraGlobalConfiguration.get().setExportStorage(swapping);

        assertEquals(300, MetricsExporter.exportFinishedBetween(0, now));
        assertEquals(1, swapping.swapped.size(), "the name was swapped for a link before the upload");
        assertEquals(1, bodies.size());
        assertFalse(new String(bodies.get(0), StandardCharsets.UTF_8).contains(SECRET.trim()), "the link's target was not sent");
        assertArrayEquals(expected, bodies.get(0), "the snapshot that was written was sent");
        assertEquals(List.of("rw-------"), swapping.permissions, "the snapshot was its owner's only");
        assertFalse(Files.exists(swapping.swapped.get(0), LinkOption.NOFOLLOW_LINKS), "the link was removed");
        assertEquals(SECRET, Files.readString(secret), "and the file it pointed at is untouched");
    }

    /** Swaps the snapshot's file for a link to the secret, then has the real storage type send it. */
    public static class Swapping extends ExportStorageConfig {
        transient ExportStorageConfig real;
        transient Path secret;
        final transient List<Path> swapped = new ArrayList<>();
        final transient List<String> permissions = new ArrayList<>();

        @Override public String getStorageType() { return "Swapping"; }
        @Override public String getCredentialsId() { return null; }

        @Override
        public void upload(Snapshot data, String fileName) throws IOException, InterruptedException {
            Path dir = MetricsStore.getInstance().getDatabaseFile().getParentFile().toPath();
            try (DirectoryStream<Path> files = Files.newDirectoryStream(dir,
                    MetricsExporter.SNAPSHOT_PREFIX + "*" + MetricsExporter.SNAPSHOT_SUFFIX)) {
                for (Path file : files) {
                    assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), file.toString());
                    if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                        permissions.add(PosixFilePermissions.toString(
                                Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)));
                    } else {
                        permissions.add("rw-------");
                    }
                    Files.delete(file);
                    Files.createSymbolicLink(file, secret);
                    swapped.add(file);
                }
            }
            real.upload(data, fileName);
        }

        @Override
        public void upload(String data, String fileName) {
            throw new UnsupportedOperationException("a snapshot is sent as it is read");
        }

        @TestExtension
        public static class DescriptorImpl extends Descriptor<ExportStorageConfig> {
        }
    }
}
