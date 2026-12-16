package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.LogRecorder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A store that could not open at startup works once the cause is fixed, without a restart. Once
 * its schema has existed, a database file deleted or replaced under it is a failure, not the
 * start of an empty new database.
 */
class StoreRecoveryTest {

    @TempDir
    Path tmp;

    @AfterEach
    void tearDown() {
        System.clearProperty(MetricsStore.DIRECTORY_PROPERTY);
        MetricsStore.setInstance(null);
    }

    @Test
    void aStoreThatCouldNotOpenAtStartupWorksOnceTheCauseIsFixed() throws Exception {
        Path dir = tmp.resolve("not-yet");
        MetricsStore store = TestStores.at(dir);
        assertEquals(-1, store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main"), "no directory yet");

        Files.createDirectories(dir);

        assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(1, store.getBuilds("app", 0, Long.MAX_VALUE).size());
    }

    @Test
    void theFirstWriteThatWorksAlsoClearsStoredAuthorNames() throws Exception {
        Path dir = tmp.resolve("restored");
        MetricsStore store = TestStores.at(dir);

        // the administrator puts back a database written by an older release, with author names
        Path backup = tmp.resolve("backup");
        Files.createDirectories(backup);
        MetricsStore older = TestStores.at(backup);
        long id = older.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main");
        older.close();
        try (Connection c = DriverManager.getConnection(url(backup));
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO commits (build_id, commit_sha, author, timestamp) VALUES (?, 'c1', 'Test Author', 500)")) {
            ps.setLong(1, id);
            ps.executeUpdate();
            try (Statement s = c.createStatement()) {
                s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            }
        }
        Files.createDirectories(dir);
        Files.copy(backup.resolve("metrics.db"), dir.resolve("metrics.db"));

        assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(0, count(dir, "SELECT COUNT(author) FROM commits"), "the names go as they do at startup");
        assertEquals(1, count(dir, "SELECT COUNT(*) FROM commits"));
    }

    @Test
    void authorNamesTheClearAtStartupMissedAreClearedByTheFirstWriteThatWorks() throws Exception {
        Path dir = tmp.resolve("missed-at-startup");
        long id = buildWithNamedCommits(dir, "c1", "c2");
        keepAuthorNames(dir);
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(100)) {
            MetricsStore store = TestStores.at(dir);
            assertEquals(List.of(Level.WARNING), levelsOf(logs, "Could not clear stored commit author names"),
                    "the clear at startup failed");
            assertEquals(2, count(dir, "SELECT COUNT(author) FROM commits"));

            stopKeepingAuthorNames(dir);
            assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0);

            assertEquals(0, count(dir, "SELECT COUNT(author) FROM commits"), "cleared without a restart");
            assertEquals(2, count(dir, "SELECT COUNT(*) FROM commits"), "the commits themselves stay");

            insertNamedCommit(dir, id, "c3");
            assertTrue(store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main") > 0);
            assertEquals(1, count(dir, "SELECT COUNT(author) FROM commits"),
                    "the clear ran once, it does not run again on every write");
            assertEquals(List.of(Level.INFO), levelsOf(logs,
                    "Pipeline DORA Metrics: cleared the author names of 2 stored commits"),
                    "logged once, when it cleared");
        }
    }

    @Test
    void authorNamesInADatabaseThatCouldNotBeWrittenAtStartupAreClearedOnceItCan() throws Exception {
        Path dir = tmp.resolve("read-only-file");
        long id = buildWithNamedCommits(dir, "c1", "c2");
        // a file Jenkins cannot write in a folder it can: the schema is there, so the store still opens
        assertTrue(dir.resolve("metrics.db").toFile().setWritable(false));
        assumeFalse(Files.isWritable(dir.resolve("metrics.db")), "this user writes read-only files, as root does");
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(100)) {
            MetricsStore store = TestStores.at(dir);
            assertEquals(List.of(Level.FINE), levelsOf(logs, "Pipeline DORA Metrics: database initialized"),
                    "the store opened");
            assertNotNull(store.health().writeOutage(), "but could not clear the names");
            assertEquals("SQLITE_READONLY", store.health().writeOutage().code);
            assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"));
            assertEquals(-1, store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main"));
            assertEquals(2, count(dir, "SELECT COUNT(author) FROM commits"));

            makeWritable(dir);
            assertTrue(store.insertBuild("app", 4, 4000, 10, "SUCCESS", "SCM", "main") > 0);

            assertEquals(0, count(dir, "SELECT COUNT(author) FROM commits"), "cleared without a restart");
            assertEquals(2, count(dir, "SELECT COUNT(*) FROM commits"), "the commits themselves stay");
            assertNull(store.health().writeOutage());

            insertNamedCommit(dir, id, "c3");
            assertTrue(store.insertBuild("app", 5, 5000, 10, "SUCCESS", "SCM", "main") > 0);
            assertEquals(1, count(dir, "SELECT COUNT(author) FROM commits"),
                    "the clear ran once, it does not run again on every write");

            assertEquals(List.of(Level.INFO), levelsOf(logs,
                    "Pipeline DORA Metrics: cleared the author names of 2 stored commits"),
                    "logged once, when it cleared");
            assertEquals(List.of(Level.FINE), levelsOf(logs, "Could not clear stored commit author names"),
                    "not tried again while the file could not be written");
            assertTrue(logs.getMessages().contains("Pipeline DORA Metrics: the database can be written to again, after "
                    + "3 failed writes; 2 builds were not recorded, Import history on the dashboard adds the ones "
                    + "Jenkins still keeps"), logs.getMessages().toString());
            List<LogRecord> loud = new ArrayList<>();
            for (LogRecord r : logs.getRecords()) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    loud.add(r);
                }
            }
            assertEquals(1, loud.size(), "one warning for the outage, nothing more: " + logs.getMessages());
        } finally {
            makeWritable(dir);
        }
    }

    @Test
    void aClearThatStillFailsOnceWritesWorkIsTriedOnceMoreNotOnEveryWrite() throws Exception {
        Path dir = tmp.resolve("refused");
        buildWithNamedCommits(dir, "c1", "c2");
        // something in the file refuses the clear itself, while builds are still written
        keepAuthorNames(dir);
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(100)) {
            MetricsStore store = TestStores.at(dir);
            for (int n = 2; n <= 5; n++) {
                assertTrue(store.insertBuild("app", n, n * 1000L, 10, "SUCCESS", "SCM", "main") > 0);
            }

            assertEquals(2, count(dir, "SELECT COUNT(author) FROM commits"), "the trigger kept them");
            assertEquals(List.of(Level.WARNING, Level.WARNING),
                    levelsOf(logs, "Could not clear stored commit author names"),
                    "tried when the store opened and after the first write that worked, then left to the next start");
        }
    }

    @Test
    void aDatabaseDeletedUnderTheStoreIsAFailureNotAnEmptyNewOne() throws Exception {
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);

        Files.delete(tmp.resolve("metrics.db"));

        assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"),
                "a write must not land in the deleted file, where nothing reads it");
        assertFalse(Files.exists(tmp.resolve("metrics.db")), "nor start a new file under the old file's log");
        assertTrue(Files.size(tmp.resolve("metrics.db-wal")) > 0, "the log is left as it was");

        // with the old file's log gone too, nothing is left to read over a new file
        Files.delete(tmp.resolve("metrics.db-wal"));
        Files.deleteIfExists(tmp.resolve("metrics.db-shm"));
        assertEquals(-1, store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main"));
        assertFalse(Files.exists(tmp.resolve("metrics.db")), "no empty database takes the place of the history");
    }

    @Test
    void aDatabaseMovedAwayAndBackLosesNothing() throws Exception {
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);

        Files.move(tmp.resolve("metrics.db"), tmp.resolve("metrics.db.moved"));
        assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"));
        assertThrows(StoreUnavailableException.class, () -> store.getBuilds("app", 0, Long.MAX_VALUE),
                "a dashboard read while it is away says so, never no builds");
        assertFalse(Files.exists(tmp.resolve("metrics.db")), "starts no file at the path");
        assertTrue(Files.size(tmp.resolve("metrics.db-wal")) > 0, "and leaves the file's log alone");

        Files.move(tmp.resolve("metrics.db.moved"), tmp.resolve("metrics.db"));
        assertTrue(store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(2, store.getBuilds("app", 0, Long.MAX_VALUE).size(), "build 1 is still there");
    }

    @Test
    void aDatabaseMovedAwayAsAReadOpensItStartsNoFileAndLosesNothing() throws Exception {
        MetricsStore store = production();
        for (int n = 1; n <= 3; n++) {
            assertTrue(store.insertBuild("app", n, n * 1000L, 10, "SUCCESS", "SCM", "main") > 0);
        }
        Path db = tmp.resolve("metrics.db");
        Path moved = tmp.resolve("metrics.db.moved");
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
        // moved after the read found the file there and before it opens it
        store.beforeOpen = () -> {
            if (once.compareAndSet(true, false)) {
                try {
                    Files.move(db, moved);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        };
        StoreUnavailableException failed = null;
        try {
            store.getBuilds("app", 0, Long.MAX_VALUE);
        } catch (StoreUnavailableException e) {
            failed = e;
        } finally {
            store.beforeOpen = null;
        }
        assertFalse(once.get(), "the file was moved as the read opened it");
        assertFalse(Files.exists(db), "the read starts no file at the path");
        assertNotNull(failed, "and says the metrics cannot be read, never no builds");
        assertTrue(Files.size(tmp.resolve("metrics.db-wal")) > 0, "the file's log is left alone");

        Files.move(moved, db);
        assertTrue(store.insertBuild("app", 4, 4000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(4, store.getBuilds("app", 0, Long.MAX_VALUE).size(), "no build was lost");
    }

    @Test
    void aDatabaseWithBuildsInItsLogIsReadAndWrittenOnceTheSchemaIsThere() throws Exception {
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        // a connection of its own keeps the log as it is while the store lets go of the file
        try (Connection held = DriverManager.getConnection(url(tmp)); Statement s = held.createStatement();
             ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM builds")) {
            assertTrue(rs.next());
            store.close();
            assertTrue(Files.size(tmp.resolve("metrics.db-wal")) > 0, "the build is in the log, not yet in the file");

            assertEquals(1, store.getBuilds("app", 0, Long.MAX_VALUE).size(), "a read opens the file with its log");
            assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0, "and so does a new write connection");
            assertTrue(store.writeConnectionOpen());
            assertEquals(2, store.getBuilds("app", 0, Long.MAX_VALUE).size());
        }
    }

    @Test
    void aFirstStartOnAnEmptyJenkinsHomeCreatesTheDatabase() throws Exception {
        assertFalse(Files.exists(tmp.resolve("metrics.db")));
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        assertTrue(Files.size(tmp.resolve("metrics.db")) > 0, "the file is made at the first start");
        assertEquals(1, store.getBuilds("app", 0, Long.MAX_VALUE).size());
        assertEquals(1, count(tmp, "SELECT COUNT(*) FROM builds"));
    }

    @Test
    void aDatabaseReplacedByAnotherFileIsAFailure() throws Exception {
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);

        Path junk = tmp.resolve("junk");
        byte[] bytes = new byte[8192];
        new java.util.Random(7).nextBytes(bytes);
        Files.write(junk, bytes);
        Files.move(junk, tmp.resolve("metrics.db"), StandardCopyOption.REPLACE_EXISTING);

        assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"));
        assertArrayEquals(bytes, Files.readAllBytes(tmp.resolve("metrics.db")), "nothing was written into it");

        Files.delete(tmp.resolve("metrics.db-wal"));
        Files.deleteIfExists(tmp.resolve("metrics.db-shm"));
        assertEquals(-1, store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main"), "it is not a database");
        assertArrayEquals(bytes, Files.readAllBytes(tmp.resolve("metrics.db")));
    }

    @Test
    void aDatabasePutBackFromABackupIsWrittenTo() throws Exception {
        MetricsStore store = production();
        assertTrue(store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        Path backup = tmp.resolve("backup");
        Files.createDirectories(backup);
        MetricsStore copy = TestStores.at(backup);
        assertTrue(copy.insertBuild("restored", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        copy.close();
        try (Connection c = DriverManager.getConnection(url(backup)); Statement s = c.createStatement()) {
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }

        Files.copy(backup.resolve("metrics.db"), tmp.resolve("restored.db"));
        Files.move(tmp.resolve("restored.db"), tmp.resolve("metrics.db"), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(tmp.resolve("metrics.db-wal"));
        Files.deleteIfExists(tmp.resolve("metrics.db-shm"));

        assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(1, count(tmp, "SELECT COUNT(*) FROM builds WHERE job_name = 'app'"),
                "the build went into the file at the path, next to what was restored");
        assertEquals(1, count(tmp, "SELECT COUNT(*) FROM builds WHERE job_name = 'restored'"));
    }

    @Test
    void aStoreThatCannotOpenAtStartupLogsOneWarningForTheWholeOutage() throws Exception {
        Path dir = tmp.resolve("read-only");
        Files.createDirectories(dir);
        TestStores.at(dir).close();
        try (Connection c = DriverManager.getConnection(url(dir)); Statement s = c.createStatement()) {
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        Files.deleteIfExists(dir.resolve("metrics.db-wal"));
        Files.deleteIfExists(dir.resolve("metrics.db-shm"));
        // a folder and file Jenkins cannot write, as after a restore with the wrong owner
        assertTrue(dir.resolve("metrics.db").toFile().setWritable(false));
        assertTrue(dir.toFile().setWritable(false));
        assumeFalse(Files.isWritable(dir.resolve("metrics.db")) || Files.isWritable(dir),
                "this user writes read-only files, as root does");
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(100)) {
            MetricsStore store = TestStores.at(dir);
            assertNotNull(store.health().writeOutage(), "the schema could not be set up at startup");
            assertEquals(-1, store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main"));
            assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"));
            makeWritable(dir);
            assertTrue(store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main") > 0);

            List<LogRecord> loud = new ArrayList<>();
            for (LogRecord r : logs.getRecords()) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    loud.add(r);
                }
            }
            assertEquals(1, loud.size(), "one warning for the outage, nothing more: " + logs.getMessages());
            assertEquals(Level.WARNING, loud.get(0).getLevel());
            assertNotNull(loud.get(0).getThrown(), "the warning carries the details");
            assertTrue(logs.getMessages().contains("Pipeline DORA Metrics: the database can be written to again, after "
                    + "3 failed writes; 2 builds were not recorded, Import history on the dashboard adds the ones "
                    + "Jenkins still keeps"), logs.getMessages().toString());
        } finally {
            makeWritable(dir);
        }
    }

    @Test
    void aDatabaseFolderThatCannotBeCreatedLogsOneWarningForTheWholeOutage() throws Exception {
        Path parent = tmp.resolve("locked");
        Files.createDirectories(parent);
        Path dir = parent.resolve("pipeline-dora-metrics");
        // a folder Jenkins cannot write, so the database's folder cannot be made in it
        assertTrue(parent.toFile().setWritable(false));
        assumeFalse(Files.isWritable(parent), "this user writes read-only folders, as root does");
        System.setProperty(MetricsStore.DIRECTORY_PROPERTY, dir.toString());
        MetricsStore.setInstance(null);
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(100)) {
            MetricsStore store = MetricsStore.getInstance();
            assertFalse(Files.exists(dir));
            assertNotNull(store.health().writeOutage(), "the schema could not be set up at startup");
            assertEquals(-1, store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main"));
            assertEquals(-1, store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main"));
            assertTrue(parent.toFile().setWritable(true));
            Files.createDirectories(dir);
            assertTrue(store.insertBuild("app", 3, 3000, 10, "SUCCESS", "SCM", "main") > 0);

            List<LogRecord> loud = new ArrayList<>();
            for (LogRecord r : logs.getRecords()) {
                if (r.getLevel().intValue() >= Level.WARNING.intValue()) {
                    loud.add(r);
                }
            }
            assertEquals(1, loud.size(), "one warning for the outage, nothing more: " + logs.getMessages());
            assertEquals(Level.WARNING, loud.get(0).getLevel());
            assertNotNull(loud.get(0).getThrown(), "the warning carries the details");
            assertEquals(List.of(Level.FINE), levelsOf(logs, "Pipeline DORA Metrics: cannot create "
                    + dir.toFile().getAbsoluteFile() + ", so builds are not recorded until it exists and Jenkins can "
                    + "write to it"), "which folder is still logged, below the warning");
            assertTrue(logs.getMessages().contains("Pipeline DORA Metrics: the database can be written to again, after "
                    + "3 failed writes; 2 builds were not recorded, Import history on the dashboard adds the ones "
                    + "Jenkins still keeps"), logs.getMessages().toString());
        } finally {
            parent.toFile().setWritable(true);
        }
    }

    @Test
    void oneFailedWriteAndOneLostBuildAreLoggedInTheSingular() throws Exception {
        MetricsStore store = TestStores.at(tmp);
        store.writeLockTimeoutMs = 200;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try {
                store.holdWriteLockUntil(held, release);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.INFO).capture(50)) {
            holder.start();
            assertTrue(held.await(10, TimeUnit.SECONDS));
            assertEquals(-1, store.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main"));
            release.countDown();
            holder.join(10_000);
            assertTrue(store.insertBuild("app", 2, 2000, 10, "SUCCESS", "SCM", "main") > 0);
            assertTrue(logs.getMessages().contains("Pipeline DORA Metrics: the database can be written to again, after "
                    + "1 failed write; 1 build was not recorded, Import history on the dashboard adds the ones "
                    + "Jenkins still keeps"), logs.getMessages().toString());
        } finally {
            release.countDown();
            holder.join(10_000);
        }
    }

    @Test
    void databaseInitializedIsInfoOnlyWhenTheSchemaWasCreated() throws Exception {
        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.FINE).capture(50)) {
            TestStores.at(tmp).close();
            assertEquals(List.of(Level.INFO), levelsOf(logs, "Pipeline DORA Metrics: database initialized"));
            TestStores.at(tmp).close();
            List<Level> levels = levelsOf(logs, "Pipeline DORA Metrics: database initialized");
            assertEquals(2, levels.size(), levels.toString());
            assertTrue(levels.contains(Level.INFO) && levels.contains(Level.FINE), "opened again, it was there: " + levels);
        }
    }

    private static List<Level> levelsOf(LogRecorder logs, String message) {
        List<Level> levels = new ArrayList<>();
        for (LogRecord r : logs.getRecords()) {
            if (message.equals(r.getMessage())) {
                levels.add(r.getLevel());
            }
        }
        return levels;
    }

    /** A database in {@code dir} with one build whose commits carry author names, as older releases wrote them. */
    private static long buildWithNamedCommits(Path dir, String... shas) throws Exception {
        Files.createDirectories(dir);
        MetricsStore older = TestStores.at(dir);
        long id = older.insertBuild("app", 1, 1000, 10, "SUCCESS", "SCM", "main");
        older.close();
        for (String sha : shas) {
            insertNamedCommit(dir, id, sha);
        }
        try (Connection c = DriverManager.getConnection(url(dir)); Statement s = c.createStatement()) {
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        Files.deleteIfExists(dir.resolve("metrics.db-wal"));
        Files.deleteIfExists(dir.resolve("metrics.db-shm"));
        assertEquals(shas.length, count(dir, "SELECT COUNT(author) FROM commits"), "the names are there to begin with");
        return id;
    }

    /** A trigger that makes the clear fail, as a file Jenkins cannot write does, for any user, root included. */
    private static void keepAuthorNames(Path dir) throws SQLException {
        try (Connection c = DriverManager.getConnection(url(dir)); Statement s = c.createStatement()) {
            s.execute("CREATE TRIGGER keep_authors BEFORE UPDATE OF author ON commits"
                    + " BEGIN SELECT RAISE(ABORT, 'kept'); END");
        }
    }

    private static void stopKeepingAuthorNames(Path dir) throws SQLException {
        try (Connection c = DriverManager.getConnection(url(dir)); Statement s = c.createStatement()) {
            s.execute("DROP TRIGGER keep_authors");
        }
    }

    private static void insertNamedCommit(Path dir, long buildId, String sha) throws SQLException {
        try (Connection c = DriverManager.getConnection(url(dir));
             PreparedStatement ps = c.prepareStatement(
                     "INSERT INTO commits (build_id, commit_sha, author, timestamp) VALUES (?, ?, 'Test Author', 500)")) {
            ps.setLong(1, buildId);
            ps.setString(2, sha);
            ps.executeUpdate();
        }
    }

    private static void makeWritable(Path dir) {
        dir.toFile().setWritable(true);
        for (String name : new String[] {"metrics.db", "metrics.db-wal", "metrics.db-shm"}) {
            dir.resolve(name).toFile().setWritable(true);
        }
    }

    /** The store as Jenkins opens it, with a file of its own, here in a temporary directory. */
    private MetricsStore production() {
        System.setProperty(MetricsStore.DIRECTORY_PROPERTY, tmp.toString());
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        assertEquals(tmp.resolve("metrics.db").toFile().getAbsoluteFile(), store.getDatabaseFile());
        return store;
    }

    private static int count(Path dir, String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url(dir));
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : -1;
        }
    }

    private static String url(Path dir) {
        return "jdbc:sqlite:" + dir.resolve("metrics.db");
    }
}
