package io.jenkins.plugins.dorametrics.store;

import com.sun.management.UnixOperatingSystemMXBean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A database that cannot be read gives no answer rather than an empty one, from every public read
 * of the store, and a read that fails leaves nothing open behind it.
 */
class UnreadableReadsTest {

    private static final long HOUR = 3_600_000L;

    /** The public methods that are not reads of the metrics, by name and parameter types. */
    private static final Set<String> NOT_READS = Set.of(
            "getNetworkFileSystem()", "getDatabaseFile()", "health()", "close()",
            "recordBuild(String,int,long,long,String,String,String,List,List)",
            "recordBuild(String,int,long,long,String,String,String,List,List,boolean)",
            "insertBuild(String,int,long,long,String,String,String)",
            "insertStage(long,String,long,String)", "insertCommit(long,String,long)",
            "insertCommit(long,String,String,long)", "renameJob(String,String)",
            "detachDeletedJob(String,long)", "cleanup(long)", "useStagePattern(String)", "isStagePatternStuck(String)");

    @TempDir
    Path dir;

    private final List<MetricsStore> stores = new ArrayList<>();
    private long now;

    @BeforeEach
    void setUp() {
        now = System.currentTimeMillis();
    }

    @AfterEach
    void tearDown() throws Exception {
        Path db = dir.resolve("metrics.db");
        if (Files.exists(db)) {
            Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-------"));
        }
        stores.forEach(MetricsStore::close);
        System.clearProperty(MetricsStore.DIRECTORY_PROPERTY);
        MetricsStore.setInstance(null);
    }

    private MetricsStore open(String url) {
        MetricsStore store = new MetricsStore(url);
        stores.add(store);
        return store;
    }

    /** The store as Jenkins opens it, on a file of its own, so it knows the file it opened. */
    private MetricsStore withBuilds() {
        System.setProperty(MetricsStore.DIRECTORY_PROPERTY, dir.toString());
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        assertEquals(dir.resolve("metrics.db").toFile().getAbsoluteFile(), store.getDatabaseFile());
        for (int i = 1; i <= 3; i++) {
            long id = store.insertBuild("app", i, now - (5 - i) * HOUR, 1000, i == 2 ? "FAILURE" : "SUCCESS", "SCM", "main");
            store.insertStage(id, "build", 500, "SUCCESS");
            store.insertCommit(id, "sha" + i, now - (6 - i) * HOUR);
        }
        return store;
    }

    private static String signature(Method m) {
        return m.getName() + Arrays.stream(m.getParameterTypes()).map(Class::getSimpleName)
                .collect(Collectors.joining(",", "(", ")"));
    }

    /** Every public read of the store, each called once, by the signature it calls. */
    private Map<String, Executable> reads(MetricsStore store) {
        JobScope all = JobScope.excluding(Set.of());
        Set<String> none = Set.of();
        long from = now - 24 * HOUR;
        MetricsStore.BuildSink sink = new MetricsStore.BuildSink() {
            @Override
            public void start(long total) {
                fail("a read that cannot be done starts no answer");
            }

            @Override
            public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
                fail("a read that cannot be done hands over no build");
            }
        };
        Map<String, Executable> reads = new LinkedHashMap<>();
        reads.put("checkReadable()", () -> {
            try {
                MetricsStore.class.getMethod("checkReadable").invoke(store);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        reads.put("getBuilds(String,long,long)", () -> store.getBuilds("app", from, now));
        reads.put("getAllBuilds(long,long)", () -> store.getAllBuilds(from, now));
        reads.put("getAllBuilds(long,long,Set)", () -> store.getAllBuilds(from, now, none));
        reads.put("getAllBuilds(long,long,JobScope)", () -> store.getAllBuilds(from, now, all));
        reads.put("streamAllBuilds(long,long,JobScope,boolean,BuildSink)", () -> store.streamAllBuilds(from, now, all, true, sink));
        reads.put("failureStreaksOpenAt(long,Set,String)", () -> store.failureStreaksOpenAt(now, none, null));
        reads.put("failureStreaksOpenAt(long,JobScope,String)", () -> store.failureStreaksOpenAt(now, all, "main"));
        reads.put("getBuildsFinishedBetween(long,long,Set)", () -> store.getBuildsFinishedBetween(from, now, none));
        reads.put("streamBuildsFinishedBetween(long,long,Set,BuildSink)", () -> store.streamBuildsFinishedBetween(from, now, none, sink));
        reads.put("getAllJobNames()", store::getAllJobNames);
        reads.put("getEarliestCommitTimestamp(long)", () -> store.getEarliestCommitTimestamp(1));
        reads.put("getStages(long)", () -> store.getStages(1));
        reads.put("getStagesByBuild(Collection)", () -> store.getStagesByBuild(List.of(1L, 2L)));
        reads.put("countSuccessfulBuilds(long,long,String)", () -> store.countSuccessfulBuilds(from, now, ".*"));
        reads.put("countSuccessfulBuilds(long,long,String,Set)", () -> store.countSuccessfulBuilds(from, now, ".*", none));
        reads.put("countSuccessfulBuilds(long,long,String,Set,String)", () -> store.countSuccessfulBuilds(from, now, "app", none, "main"));
        reads.put("countSuccessfulBuilds(long,long,String,JobScope,String)", () -> store.countSuccessfulBuilds(from, now, ".*", all, null));
        reads.put("countTotalBuilds(long,long,String)", () -> store.countTotalBuilds(from, now, ".*"));
        reads.put("countTotalBuilds(long,long,String,Set)", () -> store.countTotalBuilds(from, now, ".*", none));
        reads.put("countTotalBuilds(long,long,String,Set,String)", () -> store.countTotalBuilds(from, now, ".*", none, "main"));
        reads.put("countTotalBuilds(long,long,String,JobScope,String)", () -> store.countTotalBuilds(from, now, ".*", all, null));
        reads.put("countFinishedBuilds(long,long,String,Set,String)", () -> store.countFinishedBuilds(from, now, ".*", none, null));
        reads.put("countFinishedBuilds(long,long,String,JobScope,String)", () -> store.countFinishedBuilds(from, now, ".*", all, "main"));
        reads.put("countFailedBuilds(long,long,String)", () -> store.countFailedBuilds(from, now, ".*"));
        reads.put("countFailedBuilds(long,long,String,Set)", () -> store.countFailedBuilds(from, now, ".*", none));
        reads.put("countFailedBuilds(long,long,String,Set,String)", () -> store.countFailedBuilds(from, now, ".*", none, "main"));
        reads.put("countFailedBuilds(long,long,String,JobScope,String)", () -> store.countFailedBuilds(from, now, ".*", all, null));
        reads.put("avgLeadTimeMs(long,long,String)", () -> store.avgLeadTimeMs(from, now, ".*"));
        reads.put("avgLeadTimeMs(long,long,String,Set)", () -> store.avgLeadTimeMs(from, now, ".*", none));
        reads.put("avgLeadTimeMs(long,long,String,Set,String)", () -> store.avgLeadTimeMs(from, now, ".*", none, "main"));
        reads.put("avgLeadTimeMs(long,long,String,JobScope,String)", () -> store.avgLeadTimeMs(from, now, ".*", all, null));
        reads.put("leadTimes(long,long,String,Set,String)", () -> store.leadTimes(from, now, ".*", none, null));
        reads.put("leadTimes(long,long,String,JobScope,String)", () -> store.leadTimes(from, now, "app", all, "main"));
        reads.put("leadTimesOfJob(String,long,long,String,JobScope,String)",
                () -> store.leadTimesOfJob("app", from, now, "^app$", all, null));
        String stage = "(?i).*build.*";
        reads.put("leadTimes(long,long,String,JobScope,String,String)", () -> store.leadTimes(from, now, ".*", all, null, stage));
        reads.put("leadTimesOfJob(String,long,long,String,JobScope,String,String)",
                () -> store.leadTimesOfJob("app", from, now, "^app$", all, "main", stage));
        reads.put("countStageDeployments(long,long,String,JobScope,String,String)",
                () -> store.countStageDeployments(from, now, ".*", all, "main", stage));
        reads.put("stageDeployments(String,long,long,JobScope,String)", () -> store.stageDeployments("app", from, now, all, stage));
        reads.put("checkStageNames(String)", () -> store.checkStageNames(stage));
        reads.put("failureStreaksOpenAt(String,long,long,String,JobScope,String,String)",
                () -> store.failureStreaksOpenAt("app", from, now, ".*", all, "main", stage));
        reads.put("getJobStats(long,long,int,String)", () -> store.getJobStats(from, now, 10, "avg_dur DESC"));
        reads.put("getJobStats(long,long,int,String,Set)", () -> store.getJobStats(from, now, 10, "failure_rate DESC", none));
        reads.put("getJobStats(long,long,int,String,JobScope)", () -> store.getJobStats(from, now, 10, "avg_dur DESC", all));
        reads.put("getStageStats(long,long,int,String)", () -> store.getStageStats(from, now, 10, "avg_dur DESC"));
        reads.put("getStageStats(long,long,int,String,Set)", () -> store.getStageStats(from, now, 10, "failure_rate DESC", none));
        reads.put("getStageStats(long,long,int,String,JobScope)", () -> store.getStageStats(from, now, 10, "avg_dur DESC", all));
        return reads;
    }

    @Test
    void theReadsCalledHereAreEveryPublicReadOfTheStore() throws Exception {
        Set<String> publicMethods = Arrays.stream(MetricsStore.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()))
                .map(UnreadableReadsTest::signature)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> covered = new TreeSet<>(NOT_READS);
        covered.addAll(reads(open("jdbc:sqlite:" + dir.resolve("metrics.db"))).keySet());
        assertEquals(publicMethods, covered, "a new public read belongs in reads(), a new write in NOT_READS");
    }

    /** Every read throws {@link StoreUnavailableException}, with the safe message, and the outage is recorded. */
    private void everyReadSaysItCannotRead(MetricsStore store, String why) {
        List<String> answered = new ArrayList<>();
        reads(store).forEach((read, call) -> {
            try {
                call.execute();
                answered.add(read);
            } catch (StoreUnavailableException e) {
                assertEquals(StoreUnavailableException.MESSAGE, e.getMessage(), read);
                // MCP Server 0.245 hides most exception messages, so the type must be IllegalStateException to show this one.
                assertInstanceOf(IllegalStateException.class, e, read);
                assertTrue(e.getCause() instanceof SQLException, read + " keeps its cause for the log");
            } catch (Throwable e) {
                answered.add(read + " threw " + e);
            }
        });
        assertEquals(List.of(), answered, why + ": these answered as if the database could be read");
        StoreHealth.Outage outage = store.health().readOutage();
        assertNotNull(outage, why + ": the failed reads are recorded for the alert");
        assertEquals(reads(store).size(), outage.failures, why);
    }

    @Test
    void aDamagedFileIsNeverReadAsEmpty() throws Exception {
        byte[] noise = new byte[8192];
        new Random(42).nextBytes(noise);
        Files.write(dir.resolve("metrics.db"), noise);
        everyReadSaysItCannotRead(open("jdbc:sqlite:" + dir.resolve("metrics.db")), "damaged");
    }

    @Test
    void aMissingFileIsNeverReadAsEmpty() throws Exception {
        MetricsStore store = withBuilds();
        Files.move(dir.resolve("metrics.db"), dir.resolve("metrics.db.moved"));
        everyReadSaysItCannotRead(store, "missing");
        assertTrue(Files.notExists(dir.resolve("metrics.db")), "no empty file takes its place");

        Files.move(dir.resolve("metrics.db.moved"), dir.resolve("metrics.db"));
        assertEquals(3, store.getBuilds("app", 0, Long.MAX_VALUE).size());
        assertEquals(null, store.health().readOutage(), "a read that works ends the outage");
    }

    @Test
    void aFileThatMayNotBeReadIsNeverReadAsEmpty() throws Exception {
        MetricsStore store = withBuilds();
        Files.setPosixFilePermissions(dir.resolve("metrics.db"), PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(dir.resolve("metrics.db")), "this user reads unreadable files, as root does");
        everyReadSaysItCannotRead(store, "not readable");
    }

    @Test
    void aRowThatCannotBeReadIsNeverLeftOut() {
        MetricsStore writer = withBuilds();
        writer.insertBuild("app", 4, now - HOUR, 1000, "SUCCESS", "SCM", "b".repeat(2000));
        MetricsStore store = open("jdbc:sqlite:" + dir.resolve("metrics.db") + "?limit_length=1000");
        long from = now - 24 * HOUR;
        assertThrows(StoreUnavailableException.class, () -> store.getBuilds("app", from, now));
        assertThrows(StoreUnavailableException.class, () -> store.getAllBuilds(from, now, JobScope.excluding(Set.of())));
        assertThrows(StoreUnavailableException.class, () -> store.getBuildsFinishedBetween(from, now, Set.of()));
    }

    @Test
    void aFileReplacedBesideTheOldLogIsNeitherReadNorWritten() throws Exception {
        MetricsStore store = withBuilds();
        Path wal = dir.resolve("metrics.db-wal");
        assertTrue(Files.size(wal) > 0, "the builds are still in the log");

        // an older copy, as a backup would be, put in place while Jenkins runs
        Path other = dir.resolve("backup");
        Files.createDirectories(other);
        MetricsStore copy = open("jdbc:sqlite:" + other.resolve("metrics.db"));
        assertTrue(copy.insertBuild("restored", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        copy.close();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + other.resolve("metrics.db"));
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        Files.copy(other.resolve("metrics.db"), dir.resolve("incoming.db"));
        Files.move(dir.resolve("incoming.db"), dir.resolve("metrics.db"), StandardCopyOption.REPLACE_EXISTING);
        byte[] replacement = Files.readAllBytes(dir.resolve("metrics.db"));
        byte[] oldLog = Files.readAllBytes(wal);

        StoreUnavailableException e = assertThrows(StoreUnavailableException.class,
                () -> store.getAllBuilds(0, Long.MAX_VALUE, JobScope.excluding(Set.of())), "a dashboard read");
        assertEquals(SQLiteErrorCode.SQLITE_READONLY_DBMOVED, assertInstanceOf(SQLiteException.class, e.getCause()).getResultCode());
        assertEquals(-1, store.insertBuild("app", 9, now, 1000, "SUCCESS", "SCM", "main"), "the next build");

        DatabaseHealthMonitor monitor = new DatabaseHealthMonitor();
        assertTrue(monitor.isActivated() && monitor.isFailing(), "the alert shows");
        assertEquals("read or write to", monitor.getFailure());
        assertTrue(Arrays.equals(replacement, Files.readAllBytes(dir.resolve("metrics.db"))), "the replacement is untouched");
        assertTrue(Arrays.equals(oldLog, Files.readAllBytes(wal)), "the old file's log is untouched");
    }

    @Test
    void aPatternThatDoesNotCompileIsNotADatabaseFailure() throws Exception {
        MetricsStore store = withBuilds();
        JobScope all = JobScope.excluding(Set.of());
        assertEquals(0, store.countSuccessfulBuilds(0, now, ".*", all, "("), "a count stops at the first branch");
        assertEquals(Map.of(), store.failureStreaksOpenAt(now, all, "("));
        assertEquals(List.of(), store.leadTimes(0, now, "(", all, null));
        assertNull(store.health().readOutage(), "the database was read");
        assertFalse(new DatabaseHealthMonitor().isActivated(), "no alert");
        assertEquals(2, store.countSuccessfulBuilds(0, now, ".*", all, "main"));
    }

    private static long openFiles() {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        return ((UnixOperatingSystemMXBean) os).getOpenFileDescriptorCount();
    }

    @Test
    void failedReadsLeaveNoConnectionOpen() throws Exception {
        byte[] noise = new byte[8192];
        new Random(7).nextBytes(noise);
        Files.write(dir.resolve("metrics.db"), noise);
        MetricsStore store = open("jdbc:sqlite:" + dir.resolve("metrics.db"));
        Map<String, Executable> reads = reads(store);
        for (Executable read : reads.values()) {
            assertThrows(StoreUnavailableException.class, read);
        }
        long before = openFiles();
        for (int i = 0; i < 20; i++) {
            for (Executable read : reads.values()) {
                assertThrows(StoreUnavailableException.class, read);
            }
        }
        long after = openFiles();
        // 20 rounds of every read, so one file left open per read would be hundreds
        assertTrue(after - before < 20, before + " files open before, " + after + " after");
    }

    @Test
    void aReadThatFailsPartwayLeavesNoReadTransactionOpen() throws Exception {
        MetricsStore writer = withBuilds();
        writer.insertBuild("app", 4, now - 2 * HOUR, 1000, "SUCCESS", "SCM", "b".repeat(2000));
        writer.insertBuild("app", 5, now - HOUR, 1000, "SUCCESS", "SCM", "main");
        MetricsStore store = open("jdbc:sqlite:" + dir.resolve("metrics.db") + "?limit_length=1000");
        long from = now - 24 * HOUR;
        List<Integer> read = new ArrayList<>();
        MetricsStore.BuildSink sink = new MetricsStore.BuildSink() {
            @Override
            public void start(long total) {
            }

            @Override
            public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
                read.add(build.buildNumber);
            }
        };
        long before = openFiles();
        // the first page is one read transaction with the count, and fails partway through it
        for (int i = 0; i < 50; i++) {
            assertThrows(StoreUnavailableException.class,
                    () -> store.streamAllBuilds(from, now, JobScope.excluding(Set.of()), true, sink));
            assertThrows(StoreUnavailableException.class,
                    () -> store.streamBuildsFinishedBetween(from, now, Set.of(), sink));
        }
        assertEquals(List.of(), read, "a page is handed over only once it is read whole");
        // a later page fails after the one before it was handed over
        store.streamPageSize = 3;
        for (int i = 0; i < 50; i++) {
            assertThrows(StoreUnavailableException.class,
                    () -> store.streamAllBuilds(from, now, JobScope.excluding(Set.of()), true, sink));
            assertThrows(StoreUnavailableException.class,
                    () -> store.streamBuildsFinishedBetween(from, now, Set.of(), sink));
        }
        assertTrue(read.contains(3), "the rows before the bad one were read, so the read failed partway: " + read);
        assertTrue(openFiles() - before < 20, "no connection is left open");

        // a reader still in a transaction would keep the log from being checkpointed to the end
        writer.insertBuild("app", 6, now - HOUR / 2, 1000, "SUCCESS", "SCM", "main");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement st = conn.createStatement()) {
            st.execute("PRAGMA busy_timeout=2000");
            try (ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "no reader holds the log");
            }
        }
        File wal = dir.resolve("metrics.db-wal").toFile();
        assertEquals(0, wal.length(), "the whole log was checkpointed");
    }
}
