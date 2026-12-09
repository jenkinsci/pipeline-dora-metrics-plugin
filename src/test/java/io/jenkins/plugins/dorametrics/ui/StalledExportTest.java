package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A client that stops reading an export partway holds no read of the database, so builds
 * recorded meanwhile do not pile up in the write-ahead log: a checkpoint can still reset it.
 * Once the client reads on, the export is the builds there were when it started.
 */
class StalledExportTest {

    private static final int BUILDS = 60;
    private static final int WRITES = 400;

    private MetricsStore store;
    private Thread export;
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        if (export != null) {
            export.join(30_000);
        }
        if (store != null) {
            store.close();
        }
    }

    @Test
    void aStalledCsvExportLetsTheLogBeReset(@TempDir Path dir) throws Exception {
        stall(dir, true, 1000);
    }

    @Test
    void aStalledJsonExportLetsTheLogBeReset(@TempDir Path dir) throws Exception {
        stall(dir, false, 1000);
    }

    @Test
    void aStalledCsvExportOfManyPagesLetsTheLogBeReset(@TempDir Path dir) throws Exception {
        stall(dir, true, 7);
    }

    @Test
    void aStalledJsonExportOfManyPagesLetsTheLogBeReset(@TempDir Path dir) throws Exception {
        stall(dir, false, 7);
    }

    private void stall(Path dir, boolean csv, int pageSize) throws Exception {
        store = TestStores.pagedBy(TestStores.at(dir), pageSize);
        long now = System.currentTimeMillis();
        long first = now - 10 * 3_600_000L;
        for (int i = 0; i < BUILDS; i++) {
            store.insertBuild("app", i + 1, first + i * 60_000L, 1000, i % 4 == 0 ? "FAILURE" : "SUCCESS", "SCM", "main");
        }
        long[] control = writeAndCheckpoint(dir, "control", first);
        assertEquals(0, control[0], "without an export the log is reset");
        StringWriter whole = new StringWriter();
        DoraApiAction.writeExport(store, 0, now, 1, "UTC", JobScope.excluding(Set.of("control")), csv, () -> whole);
        String expected = whole.toString();

        CountDownLatch stalled = new CountDownLatch(1);
        StringBuilder received = new StringBuilder();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Writer client = new Writer() {
            @Override
            public void write(char[] buffer, int offset, int length) {
                received.append(buffer, offset, length);
                if (stalled.getCount() > 0 && received.length() >= expected.length() / 2) {
                    stalled.countDown();
                    try {
                        assertTrue(release.await(60, TimeUnit.SECONDS), "the test let the client read on");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        export = new Thread(() -> {
            try {
                DoraApiAction.writeExport(store, 0, now, 1, "UTC", JobScope.excluding(Set.of("control")), csv, () -> client);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        export.start();
        assertTrue(stalled.await(30, TimeUnit.SECONDS), "the export stopped halfway");
        assertTrue(received.length() < expected.length(), "the client has part of the export");

        // builds recorded while the client is stalled, starting between those still to come
        long[] held = writeAndCheckpoint(dir, "stalled", first);
        System.out.println("stalled " + (csv ? "CSV" : "JSON") + " export, pages of " + pageSize + ": after " + WRITES
                + " writes the log was " + held[1] + " bytes, checkpoint(TRUNCATE) busy=" + held[0] + ", log then "
                + held[2] + " bytes");
        assertEquals(0, held[0], "a stalled export holds no read, so the checkpoint finishes");
        assertEquals(0, held[2], "and the log is reset");

        release.countDown();
        export.join(30_000);
        assertFalse(export.isAlive());
        assertEquals(null, failure.get());
        assertEquals(expected, received.toString(), "the builds there were when the export started");
    }

    /**
     * Records WRITES builds of {@code job} that start among the others, then checkpoints with
     * TRUNCATE. Returns busy, the log's size before and after.
     */
    private long[] writeAndCheckpoint(Path dir, String job, long first) throws Exception {
        for (int i = 1; i <= WRITES; i++) {
            store.insertBuild(job, i, first + (i % BUILDS) * 60_000L + 1, 10, "SUCCESS", "USER", "main");
        }
        long before = wal(dir);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement s = c.createStatement()) {
            s.execute("PRAGMA busy_timeout=500");
            try (ResultSet rs = s.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                rs.next();
                return new long[] {rs.getLong(1), before, wal(dir)};
            }
        }
    }

    private static long wal(Path dir) throws Exception {
        Path wal = dir.resolve("metrics.db-wal");
        return Files.exists(wal) ? Files.size(wal) : 0;
    }
}
