package io.jenkins.plugins.dorametrics.store;

import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * SQLite embedded database for storing build metrics.
 * Located at JENKINS_HOME/pipeline-dora-metrics/metrics.db, or in the directory named by the
 * {@link #DIRECTORY_PROPERTY} system property.
 */
public class MetricsStore {

    private static final Logger LOGGER = Logger.getLogger(MetricsStore.class.getName());
    private static volatile MetricsStore instance;

    private static final Set<String> ALLOWED_ORDER_BY = Set.of(
            "avg_dur DESC", "avg_dur ASC", "failures DESC", "failures ASC",
            "total DESC", "total ASC", "failure_rate DESC"
    );

    /** A directory for the database instead of JENKINS_HOME, for example on local disk. */
    public static final String DIRECTORY_PROPERTY = MetricsStore.class.getName() + ".directory";

    /** Filesystem types SQLite should not be used on: its locking and syncing are unreliable there. */
    private static final Set<String> NETWORK_FILE_SYSTEMS = Set.of(
            "nfs", "nfs4", "cifs", "smb", "smbfs", "smb2", "smb3", "afpfs", "webdav", "fuse.sshfs",
            "glusterfs", "fuse.glusterfs", "ceph", "fuse.ceph", "lustre");

    private final String dbUrl;
    private final File dbFile;
    private final String networkFileSystem;

    // Writes share one connection, so this process never competes with itself for the write
    // lock, and the -wal and -shm files are not created and removed again for every write.
    private final ReentrantLock writeLock = new ReentrantLock();
    private Connection writeConnection;
    /**
     * Which file the shared write connection has open, so a file swapped or deleted under it is
     * noticed. Set under the write lock and read by every read, so volatile.
     */
    private volatile Object writeFileKey;
    /** How long a write waits for another write in this process, as busy_timeout does for other processes. */
    long writeLockTimeoutMs = 5000;
    /** How many builds each read of a streamed read takes, which bounds its memory and how long one read lasts. */
    int streamPageSize = 1000;

    private final StoreHealth health = new StoreHealth();
    /**
     * Whether the schema has been created. Until it has, every write creates it first, so a store
     * that could not open at startup works once the cause is fixed. Never once it has: a table
     * missing after that means the file was swapped or deleted, which must show as a failure,
     * not be covered by an empty new database.
     */
    private volatile boolean schemaReady;
    /**
     * Set when the stored author names could not be cleared as the store opened, for example on a
     * file Jenkins could not write then. The first write that works afterwards tries once more.
     */
    private final AtomicBoolean authorNamesLeft = new AtomicBoolean();

    private MetricsStore() {
        File dbDir = databaseDirectory();
        if (!dbDir.isDirectory() && !dbDir.mkdirs()) {
            // the schema write below fails on it too and logs the outage's one warning
            logFailedWrite("Pipeline DORA Metrics: cannot create " + dbDir
                    + ", so builds are not recorded until it exists and Jenkins can write to it",
                    new org.sqlite.SQLiteException("cannot create " + dbDir, org.sqlite.SQLiteErrorCode.SQLITE_CANTOPEN));
        }
        this.dbFile = new File(dbDir, "metrics.db");
        this.dbUrl = "jdbc:sqlite:" + dbFile.getAbsolutePath();
        // a controller stopped during a cloud export leaves the export's file here
        if (dbDir.isDirectory()) {
            MetricsExporter.removeLeftovers(dbDir.toPath());
        }
        this.networkFileSystem = networkFileSystemType(dbDir.toPath());
        if (networkFileSystem != null) {
            LOGGER.warning("Pipeline DORA Metrics: the database at " + dbFile + " is on a network filesystem ("
                    + networkFileSystem + "). SQLite is not reliable there; move it to local disk with -D"
                    + DIRECTORY_PROPERTY + "=<directory>");
        }

        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            LOGGER.log(Level.SEVERE, "SQLite JDBC driver not found", e);
        }

        initializeSchema();
    }

    /** Constructor for testing. */
    MetricsStore(String dbUrl) {
        this(dbUrl, null);
    }

    /** Constructor for testing, as if the database were on a filesystem of the given type. */
    MetricsStore(String dbUrl, String networkFileSystem) {
        this.dbUrl = dbUrl;
        this.dbFile = null;
        this.networkFileSystem = networkFileSystem;
        try {
            Class.forName("org.sqlite.JDBC");
        } catch (ClassNotFoundException e) {
            LOGGER.log(Level.SEVERE, "SQLite JDBC driver not found", e);
        }
        initializeSchema();
    }

    private static File databaseDirectory() {
        String configured = SystemProperties.getString(DIRECTORY_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            File dir = new File(configured.trim()).getAbsoluteFile();
            LOGGER.info("Pipeline DORA Metrics: keeping the database in " + dir);
            return dir;
        }
        return new File(Jenkins.get().getRootDir(), "pipeline-dora-metrics");
    }

    /** The type of the filesystem {@code dir} is on when it is a network one, otherwise null. */
    static String networkFileSystemType(Path dir) {
        try {
            String type = Files.getFileStore(dir).type();
            return isNetworkFileSystem(type) ? type : null;
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not tell which filesystem " + dir + " is on", e);
            return null;
        }
    }

    static boolean isNetworkFileSystem(String type) {
        return type != null && NETWORK_FILE_SYSTEMS.contains(type.toLowerCase(Locale.ROOT));
    }

    /** The network filesystem the database is on, or null when it is on local storage or unknown. */
    public String getNetworkFileSystem() {
        return networkFileSystem;
    }

    /** The database file, or null for a store opened by URL in tests. */
    public File getDatabaseFile() {
        return dbFile;
    }

    /** Whether reads and writes work, from memory, without touching the database. */
    public StoreHealth health() {
        return health;
    }

    /** The store if one is open, without opening one: for callers that must never wait on the database. */
    public static MetricsStore existingInstance() {
        return instance;
    }

    public static synchronized MetricsStore getInstance() {
        if (instance == null) {
            MetricsStore store = new MetricsStore();
            instance = store;
            store.useStagePattern(configuredStagePattern());
        }
        return instance;
    }

    /** Reset singleton. Used by tests to reinitialize with fresh Jenkins home. */
    public static synchronized void setInstance(MetricsStore store) {
        if (instance != null && instance != store) {
            instance.classifier.stop(CLASSIFIER_STOP_MS);
            instance.close();
        }
        instance = store;
        if (store != null) {
            store.useStagePattern(configuredStagePattern());
        }
    }

    /** Production Stage Pattern in use as the settings hold it, or null when unchecked or Jenkins is not running. */
    private static String configuredStagePattern() {
        if (Jenkins.getInstanceOrNull() == null) {
            return null;
        }
        try {
            return io.jenkins.plugins.dorametrics.DoraGlobalConfiguration.stagePatternInUse(
                    io.jenkins.plugins.dorametrics.DoraGlobalConfiguration.get());
        } catch (RuntimeException e) {
            LOGGER.log(Level.FINE, "Could not read Production Stage Pattern", e);
            return null;
        }
    }

    /** How long stopping waits for the stage name check. */
    private static final long CLASSIFIER_STOP_MS = 5000;

    /** Decides Production Stage Pattern on each stage name and job name, in the background. */
    final StageNameClassifier classifier = new StageNameClassifier(this);

    /**
     * Takes Production Stage Pattern as the settings hold it now, or null while Count Deployments
     * From a Production Stage is unchecked. The settings call this whenever either changes. The
     * stage names are checked against it in the background, and until they are the figures
     * leave the builds not checked yet out and count them.
     */
    public void useStagePattern(String pattern) {
        classifier.use(pattern);
    }

    /** Closes the shared write connection when Jenkins stops; the next write opens it again. */
    public static void closeOnShutdown() {
        MetricsStore store;
        synchronized (MetricsStore.class) {
            store = instance;
        }
        if (store == null) {
            return;
        }
        store.classifier.stop(CLASSIFIER_STOP_MS);
        if (!store.closeIfFree(2, TimeUnit.SECONDS)) {
            LOGGER.warning("Pipeline DORA Metrics: a write is still running, leaving the database to close with Jenkins");
        }
    }

    /** Closes the shared write connection unless a write holds it for longer than the timeout. */
    boolean closeIfFree(long timeout, TimeUnit unit) {
        try {
            if (!writeLock.tryLock(timeout, unit)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            closeQuietly(writeConnection);
            writeConnection = null;
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    /** Holds the write lock until {@code release} opens, for tests that need a write in progress. */
    void holdWriteLockUntil(CountDownLatch held, CountDownLatch release)
            throws InterruptedException {
        writeLock.lock();
        try {
            held.countDown();
            release.await();
        } finally {
            writeLock.unlock();
        }
    }

    /** Closes the shared write connection. A later write opens a new one. */
    public void close() {
        writeLock.lock();
        try {
            closeQuietly(writeConnection);
            writeConnection = null;
        } finally {
            writeLock.unlock();
        }
    }

    /** Whether the shared write connection is open, for tests. */
    boolean writeConnectionOpen() {
        writeLock.lock();
        try {
            return writeConnection != null && !writeConnection.isClosed();
        } catch (SQLException e) {
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    @FunctionalInterface
    interface Write<T> {
        T run(Connection conn) throws SQLException;
    }

    private <T> T write(Write<T> write) throws SQLException {
        return write(write, false);
    }

    /**
     * Runs {@code write}, after the schema if it is not there yet, and records the outcome in
     * {@link #health()}: a connection that cannot open and a lock still held after the wait
     * count as failures too, since that write is lost. A lock the caller will try again is not.
     */
    <T> T write(Write<T> write, boolean busyRetried) throws SQLException {
        createSchemaIfMissing();
        T result;
        try {
            result = writeOnce(write);
        } catch (SQLException e) {
            if (!busyRetried || !isBusy(e)) {
                writeFailed(e);
            }
            throw e;
        }
        writeSucceeded();
        if (authorNamesLeft.compareAndSet(true, false)) {
            // tried once, so a clear that fails while writes work waits for the next start
            clearCommitAuthors();
        }
        return result;
    }

    private void writeFailed(SQLException e) {
        if (health.failed(StoreHealth.Side.WRITE, e)) {
            LOGGER.log(Level.WARNING, "Pipeline DORA Metrics: cannot write to the database at " + location()
                    + ", so builds are not recorded until it works again. Manage Jenkins shows why", e);
        }
    }

    private void writeSucceeded() {
        StoreHealth.Outage ended = health.succeeded(StoreHealth.Side.WRITE);
        if (ended != null) {
            int missed = health.buildsNotRecorded();
            LOGGER.info("Pipeline DORA Metrics: the database can be written to again, after " + ended.failures
                    + (ended.failures == 1 ? " failed write" : " failed writes")
                    + (missed > 0 ? "; " + missed + (missed == 1 ? " build was" : " builds were") + " not recorded, "
                    + "Import history on the dashboard adds the ones Jenkins still keeps" : ""));
        }
    }

    /** A failed write is logged with its trace when it is about one row; the first of an outage already was. */
    private static void logFailedWrite(String what, SQLException e) {
        LOGGER.log(StoreHealth.isOutage(e) ? Level.FINE : Level.WARNING, what, e);
    }

    @FunctionalInterface
    interface Read<T, X extends Exception> {
        T run(Connection conn) throws SQLException, X;
    }

    /**
     * Runs {@code read} on a connection of its own and records the outcome in {@link #health()}.
     * The connection is closed whatever happens, which also ends a read transaction left open. A
     * read that fails, a connection that cannot open included, throws
     * {@link StoreUnavailableException}, so no caller can take it for a store with nothing in it.
     * What {@code read} throws itself, such as a sink that cannot write, passes through as it is.
     */
    <T, X extends Exception> T read(Read<T, X> read) throws X {
        T result;
        try {
            Connection conn = getConnection();
            try {
                result = read.run(conn);
            } finally {
                closeQuietly(conn);
            }
        } catch (SQLException e) {
            readFailed(e);
            throw new StoreUnavailableException(e);
        }
        readSucceeded();
        return result;
    }

    private void readFailed(SQLException e) {
        if (health.failed(StoreHealth.Side.READ, e)) {
            LOGGER.log(Level.WARNING, "Pipeline DORA Metrics: cannot read the database at " + location()
                    + ", so the dashboard, the REST API and the MCP tools say the metrics are not available until it"
                    + " works again. Manage Jenkins shows why", e);
        } else {
            LOGGER.log(Level.FINE, "Pipeline DORA Metrics: a read of the database failed", e);
        }
    }

    private void readSucceeded() {
        StoreHealth.Outage ended = health.succeeded(StoreHealth.Side.READ);
        if (ended != null) {
            LOGGER.info("Pipeline DORA Metrics: the database can be read again, after " + ended.failures
                    + " failed reads");
        }
    }

    /**
     * Reads one row, so a read outage ends once reads work again even when nothing else reads.
     *
     * @throws StoreUnavailableException when the database still cannot be read
     */
    public void checkReadable() {
        read(conn -> {
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT 1 FROM builds LIMIT 1")) {
                return rs.next();
            }
        });
    }

    private String location() {
        return dbFile != null ? dbFile.getPath() : dbUrl;
    }

    /** Which file is at the database's path now, or null when there is none or nothing to compare. */
    private Object fileKey() {
        if (dbFile == null) {
            return null;
        }
        try {
            return Files.readAttributes(dbFile.toPath(), BasicFileAttributes.class).fileKey();
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Runs {@code write} on the shared write connection, one write at a time. A transaction the
     * write left open is rolled back, and a connection that failed for any reason other than
     * another process holding the lock is closed, so the next write starts on a fresh one.
     */
    private <T> T writeOnce(Write<T> write) throws SQLException {
        try {
            if (!writeLock.tryLock(writeLockTimeoutMs, TimeUnit.MILLISECONDS)) {
                throw new org.sqlite.SQLiteException("Another write in Jenkins kept the database busy for longer than "
                        + writeLockTimeoutMs + "ms", org.sqlite.SQLiteErrorCode.SQLITE_BUSY);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while waiting to write", e);
        }
        try {
            if (writeFileKey != null && !writeFileKey.equals(fileKey())) {
                // the file was deleted or replaced: writing on would go to a file nobody reads, and
                // getConnection refuses the new one while the old file's log is still next to it
                closeQuietly(writeConnection);
                writeConnection = null;
            }
            if (writeConnection == null || writeConnection.isClosed()) {
                writeConnection = getConnection();
                writeFileKey = fileKey();
            }
            Connection conn = writeConnection;
            try {
                return write.run(conn);
            } catch (SQLException e) {
                if (!isBusy(e)) {
                    closeQuietly(conn);
                    writeConnection = null;
                }
                throw e;
            } finally {
                if (writeConnection != null) {
                    try {
                        // setAutoCommit(true) commits, so only after a rollback that worked
                        if (!writeConnection.getAutoCommit()) {
                            if (rollbackQuietly(writeConnection)) {
                                writeConnection.setAutoCommit(true);
                            } else {
                                closeQuietly(writeConnection);
                                writeConnection = null;
                            }
                        }
                    } catch (SQLException e) {
                        closeQuietly(writeConnection);
                        writeConnection = null;
                    }
                }
            }
        } finally {
            writeLock.unlock();
        }
    }

    /** How a connection opens a file that must be there already: read and write, never create. */
    private static final java.util.Properties OPEN_EXISTING = openExisting();

    private static java.util.Properties openExisting() {
        org.sqlite.SQLiteConfig config = new org.sqlite.SQLiteConfig();
        config.resetOpenMode(org.sqlite.SQLiteOpenMode.CREATE);
        return config.toProperties();
    }

    private Connection getConnection() throws SQLException {
        if (schemaReady && dbFile != null && !dbFile.exists()) {
            // SQLite would start an empty file here and delete the log the missing one left behind
            throw new org.sqlite.SQLiteException("metrics.db is missing", org.sqlite.SQLiteErrorCode.SQLITE_CANTOPEN);
        }
        Object opened = writeFileKey;
        if (opened != null && !opened.equals(fileKey()) && new File(dbFile.getPath() + "-wal").length() > 0) {
            // SQLite would read the old file's pages from its log over the file there now, and then
            // delete the log, so neither a read nor a write may open a replaced file
            throw new org.sqlite.SQLiteException("metrics.db was deleted or replaced while Jenkins was "
                    + "running, and the write-ahead log of the old file is still next to it",
                    org.sqlite.SQLiteErrorCode.SQLITE_READONLY_DBMOVED);
        }
        Runnable hook = beforeOpen;
        if (hook != null) {
            hook.run();
        }
        // once the schema is there, a file moved away after the check above fails to open rather than starting a new one
        Connection conn = schemaReady && dbFile != null
                ? DriverManager.getConnection(dbUrl, OPEN_EXISTING) : DriverManager.getConnection(dbUrl);
        try {
            try (Statement stmt = conn.createStatement()) {
                // a trigger or view in the file cannot call REGEXP or any other function of ours
                stmt.execute("PRAGMA trusted_schema=OFF");
                stmt.execute("PRAGMA busy_timeout=5000");
                stmt.execute("PRAGMA journal_mode=WAL");
                // the write connection stays open, so cap the WAL file once it has been checkpointed
                stmt.execute("PRAGMA journal_size_limit=8388608");
            }
            org.sqlite.Function.create(conn, "REGEXP", new RegexpFunction());
            return conn;
        } catch (SQLException e) {
            closeQuietly(conn);
            throw e;
        }
    }

    /**
     * {@code value REGEXP pattern} for SQL, with the same full-match Java regex semantics as
     * the job filter and the MTTR calculation, so a pattern selects the same jobs everywhere.
     * SQLite has the operator but no implementation of its own. One instance per connection,
     * and a connection is only used by one thread, so the compiled pattern can be kept.
     */
    private static final class RegexpFunction extends org.sqlite.Function {
        private String lastRegex;
        private Pattern lastPattern;

        @Override
        protected void xFunc() throws SQLException {
            // X REGEXP Y calls regexp(Y, X): the pattern comes first
            String regex = value_text(0);
            String value = value_text(1);
            if (regex == null || value == null) {
                result();
                return;
            }
            if (!regex.equals(lastRegex)) {
                lastPattern = Pattern.compile(regex);
                lastRegex = regex;
            }
            result(lastPattern.matcher(value).matches() ? 1 : 0);
        }
    }

    private void initializeSchema() {
        try {
            createSchemaIfMissing();
        } catch (SQLException e) {
            logFailedWrite("Failed to initialize metrics database, trying again on the next write", e);
        }
    }

    /** Creates the schema and clears stored author names, unless the schema is already there. */
    private void createSchemaIfMissing() throws SQLException {
        if (schemaReady) {
            return;
        }
        boolean created;
        try {
            created = writeOnce(conn -> {
                boolean existed = hasBuildsTable(conn);
                createSchema(conn);
                return !existed;
            });
        } catch (SQLException e) {
            writeFailed(e);
            throw e;
        }
        schemaReady = true;
        LOGGER.log(created ? Level.INFO : Level.FINE, "Pipeline DORA Metrics: database initialized");
        if (!clearCommitAuthors()) {
            authorNamesLeft.set(true);
        }
    }

    private static boolean hasBuildsTable(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'builds'")) {
            return rs.next();
        }
    }

    /**
     * Clears the commit author names older releases stored. Nothing reads them. Runs on every
     * start, not once, because an older release run again after a downgrade writes them again.
     *
     * @return whether the clear went through
     */
    private boolean clearCommitAuthors() {
        try {
            int cleared = write(conn -> {
                try (Statement stmt = conn.createStatement()) {
                    return stmt.executeUpdate("UPDATE commits SET author = NULL WHERE author IS NOT NULL");
                }
            });
            if (cleared > 0) {
                LOGGER.info("Pipeline DORA Metrics: cleared the author names of " + cleared + " stored commits");
            }
            return true;
        } catch (SQLException e) {
            logFailedWrite("Could not clear stored commit author names", e);
            return false;
        }
    }

    private static void createSchema(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS builds ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "job_name TEXT NOT NULL,"
                    + "build_number INTEGER NOT NULL,"
                    + "timestamp INTEGER NOT NULL,"
                    + "duration_ms INTEGER NOT NULL,"
                    + "result TEXT NOT NULL,"
                    + "trigger_type TEXT,"
                    + "branch TEXT,"
                    + "UNIQUE(job_name, build_number)"
                    + ")");

            stmt.execute("CREATE TABLE IF NOT EXISTS stages ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "build_id INTEGER NOT NULL,"
                    + "stage_name TEXT NOT NULL,"
                    + "duration_ms INTEGER NOT NULL,"
                    + "result TEXT NOT NULL,"
                    + "FOREIGN KEY (build_id) REFERENCES builds(id)"
                    + ")");

            stmt.execute("CREATE TABLE IF NOT EXISTS commits ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "build_id INTEGER NOT NULL,"
                    + "commit_sha TEXT NOT NULL,"
                    // never written, kept because older releases insert into it after a downgrade
                    + "author TEXT,"
                    + "timestamp INTEGER NOT NULL,"
                    + "FOREIGN KEY (build_id) REFERENCES builds(id)"
                    + ")");

            stmt.execute("CREATE INDEX IF NOT EXISTS idx_builds_job ON builds(job_name)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_builds_timestamp ON builds(timestamp)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_builds_result ON builds(result)");
            // a job's builds over a time, for failureStreaksOpenAt
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_builds_job_time ON builds(job_name, timestamp)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_stages_build ON stages(build_id)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_commits_build ON commits(build_id)");
            // a build's earliest commit from the index alone, for leadTimes
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_commits_build_time ON commits(build_id, timestamp)");
        }
        createStageTables(conn);
    }

    /**
     * The tables Production Stage Pattern's answers are kept in, added in this release. Older
     * releases never read them and leave them as they are, and the classifier walks what such a
     * release recorded meanwhile once it runs again. See {@link StageNameClassifier}.
     */
    static void createStageTables(Connection conn) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            // every stage name and job name decided, with the newest stage row of the name, for pruning
            stmt.execute("CREATE TABLE IF NOT EXISTS stage_name_answers ("
                    + "name TEXT PRIMARY KEY, matches INTEGER NOT NULL, last_id INTEGER NOT NULL) WITHOUT ROWID");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_stage_name_answers_last ON stage_name_answers(last_id)");
            stmt.execute("CREATE TABLE IF NOT EXISTS job_name_answers ("
                    + "name TEXT PRIMARY KEY, matches INTEGER NOT NULL) WITHOUT ROWID");
            // the matching ones only, which the reads join
            stmt.execute("CREATE TABLE IF NOT EXISTS stage_name_matches (name TEXT PRIMARY KEY) WITHOUT ROWID");
            stmt.execute("CREATE TABLE IF NOT EXISTS job_name_matches (name TEXT PRIMARY KEY) WITHOUT ROWID");
            // every job that recorded a stage, whatever the pattern, kept through retention
            stmt.execute("CREATE TABLE IF NOT EXISTS staged_jobs (name TEXT PRIMARY KEY) WITHOUT ROWID");
            stmt.execute("CREATE TABLE IF NOT EXISTS stage_pattern_state ("
                    + "id INTEGER PRIMARY KEY CHECK (id = 1),"
                    // the rules version and the pattern the answers are for
                    + "pattern_key TEXT NOT NULL,"
                    // raised by every reset
                    + "generation INTEGER NOT NULL,"
                    // random, written once, so a run notices a file replaced under it
                    + "file_id TEXT NOT NULL,"
                    // every stage row up to this id has an answer for its name
                    + "stages_upto INTEGER NOT NULL,"
                    // every build row up to this id has an answer for its job name
                    + "builds_upto INTEGER NOT NULL)");
        }
    }

    /** Whether {@code e} says a table is missing, as in a file an older release wrote. */
    static boolean noSuchTable(SQLException e) {
        return e.getMessage() != null && e.getMessage().contains("no such table");
    }

    /** Runs {@code sql} on staged_jobs with {@code args} bound in order. */
    private static void updateStaged(Connection conn, String sql, Object... args) throws SQLException {
        for (int attempt = 0; ; attempt++) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                ps.executeUpdate();
                return;
            } catch (SQLException e) {
                // a file an older release wrote, put in place while Jenkins runs, has no such table yet
                if (attempt > 0 || !noSuchTable(e)) {
                    throw e;
                }
                createStageTables(conn);
            }
        }
    }

    // === Write operations ===

    /** A stage to write alongside its build. */
    public static final class StageRow {
        final String name;
        final long durationMs;
        final String result;

        public StageRow(String name, long durationMs, String result) {
            this.name = name;
            this.durationMs = durationMs;
            this.result = result;
        }
    }

    /** A commit to write alongside its build, by id and time, which is all lead time needs. */
    public static final class CommitRow {
        final String sha;
        final long timestamp;

        public CommitRow(String sha, long timestamp) {
            this.sha = sha;
            this.timestamp = timestamp;
        }

        /** @deprecated author names are not stored, use {@link #CommitRow(String, long)} */
        @Deprecated
        public CommitRow(String sha, String author, long timestamp) {
            this(sha, timestamp);
        }
    }

    /**
     * Writes one build and the stages and commits belonging to it, in a single transaction.
     *
     * <p>The build row is upserted rather than replaced. INSERT OR REPLACE deletes the
     * conflicting row and inserts a new one, which hands out a new id, and since the foreign
     * keys on stages and commits are not enforced their old rows are left pointing at an id
     * that no longer exists. Nothing deletes those afterwards, including retention, which
     * looks its children up through their parent. Keeping the id and replacing the children
     * explicitly is what stops them accumulating.
     *
     * <p>The id comes from RETURNING because getGeneratedKeys reports 0 after an upsert that
     * updates rather than inserts.
     *
     * @return the build's id, or -1 if nothing was written
     */
    public long recordBuild(String jobName, int buildNumber, long timestamp,
                            long durationMs, String result, String triggerType, String branch,
                            List<StageRow> stages, List<CommitRow> commits) {
        return recordBuild(jobName, buildNumber, timestamp, durationMs, result, triggerType, branch, stages, commits,
                true);
    }

    /**
     * As above. With {@code countIfLost} false a build that cannot be written is not counted among the
     * builds not recorded. That is for a build read back from Jenkins' history, which was missing from
     * the store already, so an import tried during an outage does not count it again.
     */
    public long recordBuild(String jobName, int buildNumber, long timestamp,
                            long durationMs, String result, String triggerType, String branch,
                            List<StageRow> stages, List<CommitRow> commits, boolean countIfLost) {
        String upsert = "INSERT INTO builds "
                + "(job_name, build_number, timestamp, duration_ms, result, trigger_type, branch) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT(job_name, build_number) DO UPDATE SET "
                + "timestamp = excluded.timestamp, duration_ms = excluded.duration_ms, "
                + "result = excluded.result, trigger_type = excluded.trigger_type, "
                + "branch = excluded.branch "
                + "RETURNING id";

        try {
            long id = write(conn -> {
                conn.setAutoCommit(false);
                long buildId;

                try (PreparedStatement ps = conn.prepareStatement(upsert)) {
                    ps.setString(1, jobName);
                    ps.setInt(2, buildNumber);
                    ps.setLong(3, timestamp);
                    ps.setLong(4, durationMs);
                    ps.setString(5, result);
                    ps.setString(6, triggerType);
                    ps.setString(7, branch);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            conn.rollback();
                            LOGGER.log(Level.WARNING, "No id returned for " + jobName + "#" + buildNumber);
                            return -1L;
                        }
                        buildId = rs.getLong(1);
                    }
                }

                // Replace rather than add to: this build may have been recorded before.
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM stages WHERE build_id = ?")) {
                    ps.setLong(1, buildId);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = conn.prepareStatement("DELETE FROM commits WHERE build_id = ?")) {
                    ps.setLong(1, buildId);
                    ps.executeUpdate();
                }

                if (stages != null && !stages.isEmpty()) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO stages (build_id, stage_name, duration_ms, result) VALUES (?, ?, ?, ?)")) {
                        for (StageRow stage : stages) {
                            ps.setLong(1, buildId);
                            ps.setString(2, stage.name);
                            ps.setLong(3, stage.durationMs);
                            ps.setString(4, stage.result);
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                    updateStaged(conn, "INSERT OR IGNORE INTO staged_jobs (name) VALUES (?)", jobName);
                }
                if (commits != null && !commits.isEmpty()) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO commits (build_id, commit_sha, timestamp) VALUES (?, ?, ?)")) {
                        for (CommitRow commit : commits) {
                            ps.setLong(1, buildId);
                            ps.setString(2, commit.sha);
                            ps.setLong(3, commit.timestamp);
                            ps.addBatch();
                        }
                        ps.executeBatch();
                    }
                }

                conn.commit();
                return buildId;
            });
            classifier.submit();
            return id;
        } catch (SQLException e) {
            if (countIfLost && StoreHealth.isOutage(e)) {
                health.buildNotRecorded();
            }
            logFailedWrite("Failed to record build: " + jobName + "#" + buildNumber, e);
            return -1;
        }
    }

    /**
     * Upserts the build row and clears the stages and commits recorded against it, returning
     * its id so they can be written back.
     *
     * <p>Prefer {@link #recordBuild} where the stages and commits are already known: it writes
     * all three in one transaction, so the build is never briefly left without them.
     *
     * @return the build's id, or -1 if nothing was written
     */
    public long insertBuild(String jobName, int buildNumber, long timestamp,
                            long durationMs, String result, String triggerType, String branch) {
        return recordBuild(jobName, buildNumber, timestamp, durationMs, result, triggerType, branch,
                Collections.emptyList(), Collections.emptyList());
    }

    private static boolean rollbackQuietly(Connection conn) {
        if (conn == null) {
            return false;
        }
        try {
            conn.rollback();
            return true;
        } catch (SQLException e) {
            LOGGER.log(Level.FINE, "Could not roll back", e);
            return false;
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn == null) {
            return;
        }
        try {
            conn.close();
        } catch (SQLException e) {
            LOGGER.log(Level.FINE, "Could not close the connection", e);
        }
    }

    public void insertStage(long buildId, String stageName, long durationMs, String result) {
        String sql = "INSERT INTO stages (build_id, stage_name, duration_ms, result) VALUES (?, ?, ?, ?)";
        try {
            write(conn -> {
                conn.setAutoCommit(false);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setLong(1, buildId);
                    ps.setString(2, stageName);
                    ps.setLong(3, durationMs);
                    ps.setString(4, result);
                    ps.executeUpdate();
                }
                updateStaged(conn, "INSERT OR IGNORE INTO staged_jobs (name) SELECT job_name FROM builds WHERE id = ?", buildId);
                conn.commit();
                return null;
            });
            classifier.submit();
        } catch (SQLException e) {
            logFailedWrite("Failed to insert stage: " + stageName, e);
        }
    }

    public void insertCommit(long buildId, String sha, long timestamp) {
        String sql = "INSERT INTO commits (build_id, commit_sha, timestamp) VALUES (?, ?, ?)";
        try {
            write(conn -> {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setLong(1, buildId);
                    ps.setString(2, sha);
                    ps.setLong(3, timestamp);
                    return ps.executeUpdate();
                }
            });
        } catch (SQLException e) {
            logFailedWrite("Failed to insert commit: " + sha, e);
        }
    }

    /** @deprecated author names are not stored, use {@link #insertCommit(long, String, long)} */
    @Deprecated
    public void insertCommit(long buildId, String sha, String author, long timestamp) {
        insertCommit(buildId, sha, timestamp);
    }

    // === Read operations ===
    // Each throws StoreUnavailableException when the database cannot be read, never an empty answer.

    public List<BuildRecord> getBuilds(String jobName, long fromTimestamp, long toTimestamp) {
        String sql = "SELECT * FROM builds WHERE job_name = ? AND timestamp BETWEEN ? AND ? ORDER BY timestamp";
        return read(conn -> {
            List<BuildRecord> records = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, jobName);
                ps.setLong(2, fromTimestamp);
                ps.setLong(3, toTimestamp);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        records.add(BuildRecord.fromResultSet(rs));
                    }
                }
            }
            return records;
        });
    }

    public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp) {
        return getAllBuilds(fromTimestamp, toTimestamp, Collections.emptySet());
    }

    /** All builds in the window, leaving out the given job names. */
    public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp, Set<String> excludedJobs) {
        return getAllBuilds(fromTimestamp, toTimestamp, JobScope.excluding(excludedJobs));
    }

    /** All builds in the window of the jobs in scope. */
    public List<BuildRecord> getAllBuilds(long fromTimestamp, long toTimestamp, JobScope scope) {
        String sql = "SELECT * FROM builds" + startedBetween(scope) + " ORDER BY timestamp";
        return read(conn -> {
            List<BuildRecord> records = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, fromTimestamp);
                ps.setLong(2, toTimestamp);
                scope.bind(ps, 3);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        records.add(BuildRecord.fromResultSet(rs));
                    }
                }
            }
            return records;
        });
    }

    private static String startedBetween(JobScope scope) {
        return " WHERE timestamp BETWEEN ? AND ?" + scope.condition("job_name");
    }

    /** Takes the builds of a streamed read one at a time, as they are read, so none are kept. */
    public interface BuildSink {
        /** Called once, before the first build, with how many builds follow, or -1 when not counted. */
        void start(long total) throws IOException;

        /** One build, with its stages in recorded order when the read includes them. */
        void build(BuildRecord build, List<StageRecord> stages) throws IOException;

        /**
         * Which jobs to take the builds of from a page, asked once for every page when it has been
         * read and before any of its builds is handed over. Each page is a read of its own, so a
         * job can be renamed or deleted between two pages. A build left out is not handed over,
         * and the next page is read as if it had been. Every job is taken unless the sink says
         * otherwise.
         */
        default Predicate<String> jobsTaken() {
            return job -> true;
        }
    }

    /**
     * The builds {@link #getAllBuilds(long, long, JobScope)} returns, in the same order, handed to
     * {@code sink} as they are read rather than kept, in pages as {@link #streamPages} reads them.
     * When {@code counted}, {@code start} gets their number. A read that fails throws after
     * handing over the pages before it, so a caller never takes part of a period for all of it,
     * and {@code start} is not called when the first page fails.
     */
    public void streamAllBuilds(long fromTimestamp, long toTimestamp, JobScope scope, boolean counted,
                                BuildSink sink) throws IOException {
        streamPages(startedBetween(scope), fromTimestamp, toTimestamp, scope, counted, false, sink);
    }

    /** The builds of one read of {@link #streamPages}, each with its stages when asked for. */
    private static final class Page {
        final long lastId;
        final long total;
        final List<BuildRecord> builds = new ArrayList<>();
        final List<List<StageRecord>> stages = new ArrayList<>();

        Page(long lastId, long total) {
            this.lastId = lastId;
            this.total = total;
        }
    }

    /**
     * Hands {@code sink} the builds {@code where} selects with {@code lower} and {@code upper},
     * ordered by start time and then id, in pages of {@link #streamPageSize}. Each page is a read
     * of its own that has ended before its builds are handed over, so however slowly the sink
     * takes them no read transaction stays open, and SQLite can still reset its write-ahead log.
     * The first page is read before {@code start} is called, in one transaction with the highest
     * build id there is then and, when {@code counted}, the count. Every later page stops at that
     * id, so a build recorded meanwhile is not in the read. A read that fails throws
     * {@link StoreUnavailableException}, after {@code sink} got the pages before it.
     */
    private void streamPages(String where, long lower, long upper, JobScope scope, boolean counted,
                             boolean withStages, BuildSink sink) throws IOException {
        Page page = readPage(where, lower, upper, scope, counted, withStages, null, null);
        sink.start(page.total);
        while (true) {
            Predicate<String> taken = sink.jobsTaken();
            for (int i = 0; i < page.builds.size(); i++) {
                BuildRecord build = page.builds.get(i);
                if (taken.test(build.jobName)) {
                    sink.build(build, withStages ? page.stages.get(i) : Collections.emptyList());
                }
            }
            if (page.builds.size() < streamPageSize) {
                return;
            }
            page = readPage(where, lower, upper, scope, false, withStages, page,
                    page.builds.get(page.builds.size() - 1));
        }
    }

    /** One page of {@link #streamPages}: the first when {@code previous} is null, else the one after {@code after}. */
    private Page readPage(String where, long lower, long upper, JobScope scope, boolean counted, boolean withStages,
                          Page previous, BuildRecord after) {
        String builds = "SELECT * FROM builds" + where + " AND id <= ?"
                + (after == null ? "" : " AND timestamp >= ? AND (timestamp > ? OR id > ?)")
                + " ORDER BY timestamp, id LIMIT ?";
        String sql = withStages
                ? "SELECT b.*, s.id AS stage_id, s.stage_name, s.duration_ms AS stage_duration_ms,"
                        + " s.result AS stage_result FROM (" + builds + ") b"
                        + " LEFT JOIN stages s ON s.build_id = b.id ORDER BY b.timestamp, b.id, s.id"
                : builds;
        return read(conn -> {
            long lastId;
            long total = -1;
            if (previous == null) {
                // the id, the count and the first page of the same moment
                conn.setAutoCommit(false);
                try (Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery("SELECT COALESCE(MAX(id), 0) FROM builds")) {
                    lastId = rs.next() ? rs.getLong(1) : 0;
                }
                if (counted) {
                    total = count(conn, where + " AND id <= ?", lower, upper, scope, lastId);
                }
            } else {
                lastId = previous.lastId;
            }
            Page page = new Page(lastId, total);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, lower);
                ps.setLong(2, upper);
                int index = scope.bind(ps, 3);
                ps.setLong(index++, lastId);
                if (after != null) {
                    ps.setLong(index++, after.timestamp);
                    ps.setLong(index++, after.timestamp);
                    ps.setLong(index++, after.id);
                }
                ps.setInt(index, streamPageSize);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long id = rs.getLong("id");
                        int last = page.builds.size() - 1;
                        if (last < 0 || page.builds.get(last).id != id) {
                            page.builds.add(BuildRecord.fromResultSet(rs));
                            page.stages.add(new ArrayList<>());
                            last++;
                        }
                        if (withStages) {
                            long stageId = rs.getLong("stage_id");
                            if (!rs.wasNull()) {
                                page.stages.get(last).add(new StageRecord(stageId, id, rs.getString("stage_name"),
                                        rs.getLong("stage_duration_ms"), rs.getString("stage_result")));
                            }
                        }
                    }
                }
            }
            if (previous == null) {
                conn.commit();
            }
            return page;
        });
    }

    private static long count(Connection conn, String where, long fromMs, long toMs, JobScope scope, long lastId)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM builds" + where)) {
            ps.setLong(1, fromMs);
            ps.setLong(2, toMs);
            ps.setLong(scope.bind(ps, 3), lastId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        }
    }

    /**
     * For every job whose failures had not been fixed yet at {@code beforeMs}, when its run of
     * failures began: the earliest FAILURE after that job's last SUCCESS before that moment.
     * Lets a recovery inside a window be measured from a failure that started before it.
     */
    public java.util.Map<String, Long> failureStreaksOpenAt(long beforeMs, Set<String> excludedJobs,
                                                             String branchPattern) {
        return failureStreaksOpenAt(beforeMs, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public java.util.Map<String, Long> failureStreaksOpenAt(long beforeMs, JobScope scope, String branchPattern) {
        String sql = "SELECT f.job_name, MIN(f.timestamp) FROM builds f"
                + " WHERE f.timestamp < ? AND f.result = 'FAILURE'"
                + branchCondition("f.branch", branchPattern)
                + " AND NOT EXISTS (SELECT 1 FROM builds s WHERE s.job_name = f.job_name"
                + " AND s.result = 'SUCCESS' AND s.timestamp > f.timestamp AND s.timestamp < ?"
                + branchCondition("s.branch", branchPattern) + ")"
                + scope.condition("f.job_name")
                + " GROUP BY f.job_name";
        return read(conn -> {
            java.util.Map<String, Long> starts = new java.util.HashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int index = 1;
                ps.setLong(index++, beforeMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                ps.setLong(index++, beforeMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                scope.bind(ps, index);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        starts.put(rs.getString(1), rs.getLong(2));
                    }
                }
            } catch (SQLException e) {
                if (!patternFailed(e)) {
                    throw e;
                }
                LOGGER.log(Level.WARNING, "Failed to query open failure streaks", e);
            }
            return starts;
        });
    }

    /**
     * As above, over production deployments, for each job with a deployment that passed from
     * {@code fromMs} to {@code toMs}: the earliest failed deployment after that job's last successful
     * one before {@code fromMs}. Only those jobs, since only a deployment that passed in the window
     * can end a failure open at its start. A build that deployed nothing neither opens nor ends one.
     * The answer also gives, by job, the builds from that last successful deployment to the window
     * not checked against the pattern yet, and when the first of them ended. The job pattern, the
     * branch pattern and the scope apply first, and only the job of exactly this name when
     * {@code jobName} is set.
     */
    public OpenFailures failureStreaksOpenAt(String jobName, long fromMs, long toMs, String jobPattern, JobScope scope,
                                             String branchPattern, String stagePattern) {
        boolean filtered = jobPattern != null && !".*".equals(jobPattern);
        return read(conn -> {
            StageMarks marks = stagePattern == null ? null : stageMarks(conn, stagePattern);
            OpenFailures open = new OpenFailures();
            try (PreparedStatement ps = conn.prepareStatement(
                    failureStreaksOpenAtSql(jobName != null, filtered, scope, branchPattern, marks))) {
                int index = 1;
                if (jobName != null) {
                    ps.setString(index++, jobName);
                }
                ps.setLong(index++, fromMs);
                ps.setLong(index++, toMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                if (filtered) {
                    ps.setString(index++, jobPattern);
                }
                index = scope.bind(ps, index);
                index = marks == null ? index : marks.bind(ps, index);
                ps.setLong(index++, fromMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                index = marks == null ? index : marks.bind(ps, index);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                index = marks == null ? index : marks.bind(ps, index);
                index = marks == null ? index : marks.bind(ps, index);
                ps.setLong(index++, fromMs);
                if (branchPattern != null) {
                    ps.setString(index, branchPattern);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                    String job = rs.getString(1);
                    long timestamp = rs.getLong(4);
                    long durationMs = rs.getLong(5);
                    String result = rs.getString(6);
                    if (PENDING.equals(result)) {
                        open.pendingBefore.merge(job, 1, Integer::sum);
                        open.firstPendingEnd.merge(job, Math.min(timestamp + durationMs, fromMs), Math::min);
                    } else {
                        open.before.computeIfAbsent(job, k -> new ArrayList<>())
                                .add(new BuildRecord(rs.getLong(2), job, rs.getInt(3), timestamp, durationMs, result,
                                        null, null));
                    }
                }
            }
            open.before.forEach((job, builds) -> {
                    builds.sort(Comparator.comparingLong((BuildRecord b) -> b.timestamp + b.durationMs)
                            .thenComparingLong(b -> b.timestamp).thenComparingInt(b -> b.buildNumber));
                    Long failureStart = null;
                    BuildRecord newestFailure = null;
                    BuildRecord newestSuccess = null;
                    for (BuildRecord build : builds) {
                        if (build.isFailure()) {
                            if (newestSuccess != null && isNewer(newestSuccess, build)) {
                                continue;
                            }
                            failureStart = failureStart == null ? build.timestamp
                                    : Math.min(failureStart, build.timestamp);
                            if (newestFailure == null || isNewer(build, newestFailure)) {
                                newestFailure = build;
                            }
                        } else if (build.isSuccess()) {
                            if (newestSuccess == null || isNewer(build, newestSuccess)) {
                                newestSuccess = build;
                            }
                            if (failureStart != null && (newestFailure == null || isNewer(build, newestFailure))) {
                                failureStart = null;
                                newestFailure = null;
                            }
                        }
                    }
                    if (failureStart != null) {
                        open.starts.put(job, failureStart);
                    }
                });
            } catch (SQLException e) {
                if (!patternFailed(e)) {
                    throw e;
                }
                LOGGER.log(Level.WARNING, "Failed to query open failure streaks", e);
            }
            return open;
        });
    }

    /**
     * The query of the method above. The jobs come through idx_builds_timestamp, or
     * idx_builds_job_time for one job, then each job's last successful deployment before the window
     * and its builds since then through idx_builds_job_time, each build's stages through
     * idx_stages_build. The unary plus keeps SQLite off idx_builds_result, and LIMIT -1 keeps the
     * deployment of each build worked out once rather than once for each column that reads it.
     */
    private static boolean isNewer(BuildRecord build, BuildRecord other) {
        return build.timestamp > other.timestamp
                || (build.timestamp == other.timestamp && build.buildNumber > other.buildNumber);
    }

    static String failureStreaksOpenAtSql(boolean byName, boolean filtered, JobScope scope, String branchPattern,
            StageMarks marks) {
        return jobsAndStarts(byName, filtered, scope, branchPattern, marks, true)
                + "SELECT job_name, id, build_number, timestamp, duration_ms, d FROM ("
                + "SELECT f.job_name, f.id, f.build_number, "
                + (marks == null ? "f.result" : deployedResult("f", marks)) + " AS d, f.timestamp, f.duration_ms"
                + " FROM starts st JOIN builds f ON f.job_name = st.job_name"
                + " AND f.timestamp >= st.since AND f.timestamp < ?"
                + branchCondition("f.branch", branchPattern)
                + " LIMIT -1) WHERE d IN ('SUCCESS', 'FAILURE', '" + PENDING + "')";
    }

    /**
     * By job, the start of the earliest failed deployment still open as a window starts, and of
     * the builds from the job's last successful deployment before the window that are not checked
     * against Production Stage Pattern yet, how many there are and when the first of them ended.
     */
    public static final class OpenFailures {
        private final HashMap<String, Long> starts = new HashMap<>();
        private final HashMap<String, Long> firstPendingEnd = new HashMap<>();
        private final HashMap<String, Integer> pendingBefore = new HashMap<>();
        /** Tracked builds from the settling success up to the window, by job. */
        private final HashMap<String, List<BuildRecord>> before = new HashMap<>();

        /** By job, when the earliest failed deployment still open began. */
        public Map<String, Long> starts() {
            return Collections.unmodifiableMap(starts);
        }

        /** By job, when the first build not checked yet ended. */
        public Map<String, Long> firstPendingEnd() {
            return Collections.unmodifiableMap(firstPendingEnd);
        }

        /** By job, how many builds are not checked yet. */
        public Map<String, Integer> pendingBefore() {
            return Collections.unmodifiableMap(pendingBefore);
        }

        public Map<String, List<BuildRecord>> before() {
            return before;
        }
    }

    /**
     * Builds that finished after {@code afterMs} and no later than {@code untilMs}, leaving out
     * the given job names. A build is stored when it finishes, so this is what an export that
     * ran at {@code afterMs} could not have seen yet, however long before that the build started.
     */
    public List<BuildRecord> getBuildsFinishedBetween(long afterMs, long untilMs, Set<String> excludedJobs) {
        JobScope scope = JobScope.excluding(excludedJobs);
        String sql = "SELECT * FROM builds" + finishedBetween(scope) + " ORDER BY timestamp";
        return read(conn -> {
            List<BuildRecord> records = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, afterMs);
                ps.setLong(2, untilMs);
                scope.bind(ps, 3);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        records.add(BuildRecord.fromResultSet(rs));
                    }
                }
            }
            return records;
        });
    }

    private static String finishedBetween(JobScope scope) {
        return " WHERE timestamp + duration_ms > ? AND timestamp + duration_ms <= ?" + scope.condition("job_name");
    }

    /**
     * The builds {@link #getBuildsFinishedBetween} returns, in the same order, each with its
     * stages, handed to {@code sink} as they are read rather than kept, in pages as
     * {@link #streamPages} reads them, and counted. Throws when a read fails, as
     * {@link #streamAllBuilds} does.
     */
    public void streamBuildsFinishedBetween(long afterMs, long untilMs, Set<String> excludedJobs, BuildSink sink)
            throws IOException {
        JobScope scope = JobScope.excluding(excludedJobs);
        // ties on start time in the id order getBuildsFinishedBetween reads them in, through idx_builds_timestamp
        streamPages(finishedBetween(scope), afterMs, untilMs, scope, true, true, sink);
    }

    public List<String> getAllJobNames() {
        String sql = "SELECT DISTINCT job_name FROM builds ORDER BY job_name";
        return read(conn -> {
            List<String> names = new ArrayList<>();
            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    names.add(rs.getString("job_name"));
                }
            }
            return names;
        });
    }

    public long getEarliestCommitTimestamp(long buildId) {
        String sql = "SELECT MIN(timestamp) FROM commits WHERE build_id = ?";
        return read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, buildId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            }
        });
    }

    public List<StageRecord> getStages(long buildId) {
        String sql = "SELECT * FROM stages WHERE build_id = ? ORDER BY id";
        return read(conn -> {
            List<StageRecord> records = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, buildId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        records.add(new StageRecord(
                                rs.getLong("id"),
                                rs.getLong("build_id"),
                                rs.getString("stage_name"),
                                rs.getLong("duration_ms"),
                                rs.getString("result")
                        ));
                    }
                }
            }
            return records;
        });
    }

    /**
     * The stages of many builds at once, keyed by build id, each list in recorded order.
     * One query per few hundred builds instead of one per build, which is what made exporting
     * a month of history slow.
     */
    public java.util.Map<Long, List<StageRecord>> getStagesByBuild(java.util.Collection<Long> buildIds) {
        List<Long> ids = new ArrayList<>(buildIds);
        return read(conn -> {
            java.util.Map<Long, List<StageRecord>> byBuild = new java.util.HashMap<>();
            for (int start = 0; start < ids.size(); start += STAGE_BATCH) {
                List<Long> chunk = ids.subList(start, Math.min(ids.size(), start + STAGE_BATCH));
                StringBuilder sql = new StringBuilder("SELECT * FROM stages WHERE build_id IN (");
                for (int i = 0; i < chunk.size(); i++) {
                    sql.append(i == 0 ? "?" : ",?");
                }
                sql.append(") ORDER BY id");
                try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
                    for (int i = 0; i < chunk.size(); i++) {
                        ps.setLong(i + 1, chunk.get(i));
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            StageRecord stage = new StageRecord(
                                    rs.getLong("id"),
                                    rs.getLong("build_id"),
                                    rs.getString("stage_name"),
                                    rs.getLong("duration_ms"),
                                    rs.getString("result"));
                            byBuild.computeIfAbsent(stage.buildId, k -> new ArrayList<>()).add(stage);
                        }
                    }
                }
            }
            return byBuild;
        });
    }

    private static final int STAGE_BATCH = 500;

    // === Optimized aggregate queries ===

    public long countSuccessfulBuilds(long fromMs, long toMs, String jobPattern) {
        return countSuccessfulBuilds(fromMs, toMs, jobPattern, Collections.emptySet());
    }

    public long countSuccessfulBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs) {
        return countSuccessfulBuilds(fromMs, toMs, jobPattern, excludedJobs, null);
    }

    /** As above, counting only builds on a branch matching {@code branchPattern}, or all when it is null. */
    public long countSuccessfulBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                      String branchPattern) {
        return countSuccessfulBuilds(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public long countSuccessfulBuilds(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        return executeCount(fromMs, toMs, jobPattern, "AND +result = 'SUCCESS'", scope, branchPattern);
    }

    public long countTotalBuilds(long fromMs, long toMs, String jobPattern) {
        return countTotalBuilds(fromMs, toMs, jobPattern, Collections.emptySet());
    }

    public long countTotalBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs) {
        return countTotalBuilds(fromMs, toMs, jobPattern, excludedJobs, null);
    }

    /** As above, counting only builds on a branch matching {@code branchPattern}, or all when it is null. */
    public long countTotalBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                 String branchPattern) {
        return countTotalBuilds(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public long countTotalBuilds(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        return executeCount(fromMs, toMs, jobPattern, "", scope, branchPattern);
    }

    /**
     * Builds that finished: SUCCESS, UNSTABLE or FAILURE. Counting every successful build, these
     * are the deployments, passed or not. An aborted build, one that was never built, or one with
     * no result deployed nothing.
     */
    public long countFinishedBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                    String branchPattern) {
        return countFinishedBuilds(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public long countFinishedBuilds(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        return executeCount(fromMs, toMs, jobPattern, finished("result"), scope, branchPattern);
    }

    // === Production deployments, with Count Deployments From a Production Stage checked ===

    /** Where {@link #countStageDeployments} puts the successful deployments. */
    public static final int SUCCESSFUL_DEPLOYMENTS = 0;
    /** Where it puts the deployments that passed, were unstable or failed. */
    public static final int DEPLOYMENTS = 1;
    /** Where it puts the failed deployments. */
    public static final int FAILED_DEPLOYMENTS = 2;
    /** Where it puts the builds not checked against the pattern yet, always last. */
    public static final int PENDING_BUILDS = 3;

    /**
     * Counts the production deployments of a period: {@link #SUCCESSFUL_DEPLOYMENTS}, the ones that
     * passed, were unstable or failed, {@link #FAILED_DEPLOYMENTS}, and the builds not checked against
     * the pattern yet. A deployment is a build that ran a stage matching {@code stagePattern}, or a
     * build of a job that never recorded a stage whose job name matches it, as {@link #deployedResult}
     * works out. A build the background check has not reached is in none of the first three. The job
     * pattern, the branch pattern and the scope apply first.
     */
    public long[] countStageDeployments(long fromMs, long toMs, String jobPattern, JobScope scope,
                                        String branchPattern, String stagePattern) {
        stageCountsRead.incrementAndGet();
        boolean filtered = jobPattern != null && !".*".equals(jobPattern);
        return read(conn -> {
            StageMarks marks = stageMarks(conn, stagePattern);
            try (PreparedStatement ps = conn.prepareStatement(
                    countStageDeploymentsSql(filtered, scope, branchPattern, marks))) {
                int index = marks.bind(ps, 1);
                ps.setLong(index++, fromMs);
                ps.setLong(index++, toMs);
                if (filtered) {
                    ps.setString(index++, jobPattern);
                }
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                scope.bind(ps, index);
                try (ResultSet rs = ps.executeQuery()) {
                    long[] counts = new long[PENDING_BUILDS + 1];
                    if (rs.next()) {
                        for (int i = 0; i < counts.length; i++) {
                            counts[i] = rs.getLong(i + 1);
                        }
                    }
                    return counts;
                }
            } catch (SQLException e) {
                if (!patternFailed(e)) {
                    throw e;
                }
                LOGGER.log(Level.FINE, "Deployment count failed", e);
                return new long[PENDING_BUILDS + 1];
            }
        });
    }

    /**
     * The query of {@link #countStageDeployments}, read through idx_builds_timestamp and
     * idx_stages_build. LIMIT -1 keeps SQLite from copying the result into each SUM, which would
     * work it out once for each.
     */
    static String countStageDeploymentsSql(boolean filtered, JobScope scope, String branchPattern, StageMarks marks) {
        return "SELECT SUM(d = 'SUCCESS'), SUM(d IN ('SUCCESS', 'UNSTABLE', 'FAILURE')), SUM(d = 'FAILURE'),"
                + " SUM(d = 'PENDING') FROM (SELECT "
                + deployedResult("b", marks) + " AS d FROM builds b WHERE b.timestamp BETWEEN ? AND ?"
                + (filtered ? " AND b.job_name REGEXP ?" : "")
                + branchCondition("b.branch", branchPattern)
                + scope.condition("b.job_name") + " LIMIT -1)";
    }

    /**
     * The production deployments of a period that passed, were unstable or failed, each as its
     * build with the deployment's result in place of the build's, and the builds not checked
     * against the pattern yet, as PENDING, in the order they started. Of the job of exactly this
     * name when {@code jobName} is set, and of the jobs in scope.
     */
    public List<BuildRecord> stageDeployments(String jobName, long fromMs, long toMs, JobScope scope,
                                              String stagePattern) {
        return read(conn -> {
            StageMarks marks = stageMarks(conn, stagePattern);
            List<BuildRecord> records = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(stageDeploymentsSql(jobName != null, scope, marks))) {
                int index = marks.bind(ps, 1);
                if (jobName != null) {
                    ps.setString(index++, jobName);
                }
                ps.setLong(index++, fromMs);
                ps.setLong(index++, toMs);
                scope.bind(ps, index);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        records.add(BuildRecord.fromResultSet(rs));
                    }
                }
            }
            return records;
        });
    }

    /** The query of {@link #stageDeployments}. LIMIT -1 keeps the outer filter from being worked into the inner one. */
    static String stageDeploymentsSql(boolean byName, JobScope scope, StageMarks marks) {
        return "SELECT * FROM (SELECT b.id, b.job_name, b.build_number, b.timestamp, b.duration_ms, "
                + deployedResult("b", marks) + " AS result, b.trigger_type, b.branch FROM builds b WHERE "
                + (byName ? "b.job_name = ? AND " : "") + "b.timestamp BETWEEN ? AND ?"
                + scope.condition("b.job_name") + " LIMIT -1)"
                + " WHERE result IN ('SUCCESS', 'UNSTABLE', 'FAILURE', 'PENDING') ORDER BY timestamp";
    }

    /** The result {@link #deployedResult} gives a build the background check has not reached. */
    public static final String PENDING = "PENDING";

    /**
     * How far the answers for one read's pattern go, read in the read's own transaction, so the
     * marks and the rows the statements read come from one snapshot.
     */
    static final class StageMarks {
        /** The answers are for another pattern, or there are none, so every build is pending. */
        final boolean behind;
        /** Every stage row up to this id has an answer for its name. */
        final long stagesUpTo;

        StageMarks(boolean behind, long stagesUpTo) {
            this.behind = behind;
            this.stagesUpTo = stagesUpTo;
        }

        /** Binds what {@link #deployedResult} asks for from {@code index}. */
        int bind(PreparedStatement ps, int index) throws SQLException {
            if (!behind) {
                ps.setLong(index++, stagesUpTo);
            }
            return index;
        }
    }

    /**
     * Starts the read transaction of a stage mode read and reads where the answers for
     * {@code stagePattern} stand. When they are for another pattern, or rows are past their
     * marks, the background check is started, which it already is in most cases.
     */
    private StageMarks stageMarks(Connection conn, String stagePattern) throws SQLException {
        Runnable hook = beforeStageRead;
        if (hook != null) {
            hook.run();
        }
        conn.setAutoCommit(false);
        StageNameClassifier.State state = StageNameClassifier.state(conn);
        if (state == null || !StageNameClassifier.key(stagePattern).equals(state.key)) {
            classifier.submit();
            return new StageMarks(true, 0);
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT EXISTS (SELECT 1 FROM stages WHERE id > ?)"
                + " OR EXISTS (SELECT 1 FROM builds WHERE id > ?)")) {
            ps.setLong(1, state.stagesUpTo);
            ps.setLong(2, state.buildsUpTo);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next() && rs.getBoolean(1)) {
                    classifier.submit();
                }
            }
        }
        return new StageMarks(false, state.stagesUpTo);
    }

    /**
     * The result of the production deployment build {@code alias} ran, or null when it ran none,
     * or PENDING when the background check has not reached it. The stages of the build that
     * match the pattern decide, each stage name on its own. An attempt that was aborted or not
     * built does not count, so a name with no other attempt drops out, and with no name left the
     * build ran none. When a name never passed or was unstable on any attempt, the deployment
     * failed, so a region that failed fails it even when another passed, while a deploy stage
     * that passed on a retry has passed. When each name passed or was unstable, the deployment
     * has the build's own result, and an aborted or not built build deployed successfully, since
     * production got the change and nothing failed. A build of a job that never recorded a stage,
     * as a freestyle job, ran one when its job name matches the pattern, with the build's own
     * result. A build with stages that match nothing ran none, whatever its job is called, and so
     * did a Pipeline build that failed before its first stage. Each build's matching stages are
     * read once through idx_stages_build, and a failed one is checked against the other attempts
     * of its name. A job name over the cap never matches, and its answer is not looked for.
     */
    static String deployedResult(String alias, StageMarks marks) {
        if (marks.behind) {
            return "'" + PENDING + "'";
        }
        return "(CASE WHEN " + alias + ".id IN (SELECT build_id FROM stages WHERE id > ?) THEN '" + PENDING + "' ELSE"
                + " (CASE (SELECT MAX(CASE WHEN stg.result IN ('SUCCESS', 'UNSTABLE') THEN 1"
                + " WHEN stg.result = 'FAILURE' AND NOT EXISTS (SELECT 1 FROM stages stg_ok WHERE stg_ok.build_id = "
                + alias + ".id AND stg_ok.stage_name = stg.stage_name AND stg_ok.result IN ('SUCCESS', 'UNSTABLE'))"
                + " THEN 2 ELSE 0 END) FROM stages stg WHERE stg.build_id = " + alias + ".id AND"
                + " stg.stage_name IN (SELECT name FROM stage_name_matches))"
                + " WHEN 2 THEN 'FAILURE'"
                + " WHEN 1 THEN CASE WHEN " + alias + ".result IN ('ABORTED', 'NOT_BUILT') THEN 'SUCCESS' ELSE "
                + alias + ".result END"
                + " WHEN 0 THEN NULL"
                + " ELSE CASE WHEN NOT EXISTS (SELECT 1 FROM stages stg_any WHERE stg_any.build_id = " + alias + ".id) THEN"
                + " CASE WHEN " + alias + ".job_name IN (SELECT name FROM staged_jobs) THEN NULL"
                + " WHEN " + alias + ".job_name IN (SELECT name FROM job_name_matches) THEN " + alias + ".result"
                + " WHEN length(CAST(" + alias + ".job_name AS BLOB)) > " + GuardedPattern.MAX_NAME_BYTES
                + " OR length(" + alias + ".job_name) > " + GuardedPattern.MAX_NAME_LENGTH + " THEN NULL"
                + " WHEN NOT EXISTS (SELECT 1 FROM job_name_answers jna WHERE jna.name = " + alias + ".job_name)"
                + " THEN '" + PENDING + "' END END END) END)";
    }

    /**
     * Keeps the successful builds, through idx_builds_result left aside by the unary plus. With
     * {@code marks} set an aborted or not built build may have deployed successfully, so the
     * builds that ended in neither failure nor unstable are kept for {@link #deployedSuccessfully}.
     */
    private static String succeeded(String column, StageMarks marks) {
        return marks == null ? " AND +" + column + " = 'SUCCESS'" : " AND +" + column + " IN ('SUCCESS', 'ABORTED', 'NOT_BUILT')";
    }

    /** Keeps the builds whose production deployment passed, or nothing more when {@code marks} is null. */
    private static String deployedSuccessfully(String alias, StageMarks marks) {
        return marks == null ? "" : " AND " + deployedResult(alias, marks) + " = 'SUCCESS'";
    }

    /** Binds what {@link #deployedSuccessfully} asks for, and nothing when {@code marks} is null. */
    private static int bind(StageMarks marks, PreparedStatement ps, int index) throws SQLException {
        return marks == null ? index : marks.bind(ps, index);
    }

    /** Runs as each stage mode read starts, for tests. */
    volatile Runnable beforeStageRead;
    /** How many times production deployments were counted, for tests. */
    final java.util.concurrent.atomic.AtomicLong stageCountsRead = new java.util.concurrent.atomic.AtomicLong();

    /** Runs as the background check starts testing each name, on its thread, for tests. */
    volatile Runnable beforeNameTest;

    /** Runs before the background check commits a batch of answers, on its thread, for tests. */
    volatile Runnable beforeAnswersCommit;

    /** Runs as a connection is about to open the file, after the checks on it, for tests. */
    volatile Runnable beforeOpen;

    /** Runs as the background check hands its thread a run, after it took the thread, for tests. */
    volatile Runnable beforeSubmit;

    /** Waits for the background check to catch up with the pattern in use, for tests. */
    boolean classifyNow(long timeoutMs) throws Exception {
        return classifier.runNow(timeoutMs);
    }

    /** Whether the background check found {@code pattern} taking more than ten seconds on one name. */
    public boolean isStagePatternStuck(String pattern) {
        return pattern != null && pattern.equals(classifier.stuckPattern());
    }

    /** The most recent stage rows the check of a pattern reads. */
    static final int CHECK_ROWS = 50_000;
    /** The most distinct names among them it tests. */
    static final int CHECK_NAMES = 2_000;
    /** How many characters its tests may read in all. */
    static final long CHECK_READS = 20_000_000;

    /** What the check of Production Stage Pattern found among the recorded stages. */
    public static final class StageNameCheck {
        /** The names it matched, in order. */
        public final List<String> names;
        /** Whether every name it read was tested, rather than some left when the reads ran out. */
        public final boolean complete;

        StageNameCheck(List<String> names, boolean complete) {
            this.names = names;
            this.complete = complete;
        }
    }

    /**
     * The stage names {@code regex} matches among the distinct names of the newest
     * {@link #CHECK_ROWS} stage rows, at most {@link #CHECK_NAMES} of them, for the check of
     * Production Stage Pattern. A stage name is build data of a job the user may not read, so
     * only an administrator is shown them. Each name is tested within the per-name budget, and
     * all of them within {@link #CHECK_READS}. It writes nothing and does not use the answers of
     * the background check.
     *
     * @throws StoreUnavailableException when the database cannot be read
     */
    public StageNameCheck checkStageNames(String regex) {
        GuardedPattern pattern = new GuardedPattern(regex);
        List<String> recorded = read(conn -> {
            List<String> names = new ArrayList<>();
            // a name over the byte cap never matches, so it is not read
            try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT stage_name FROM"
                    + " (SELECT stage_name FROM stages ORDER BY id DESC LIMIT ?)"
                    + " WHERE length(CAST(stage_name AS BLOB)) <= " + GuardedPattern.MAX_NAME_BYTES + " LIMIT ?")) {
                ps.setInt(1, CHECK_ROWS);
                ps.setInt(2, CHECK_NAMES);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        names.add(rs.getString(1));
                    }
                }
            }
            return names;
        });
        List<String> matching = new ArrayList<>();
        long[] spent = new long[1];
        boolean complete = true;
        for (String name : recorded) {
            GuardedPattern.Answer answer = pattern.test(name, CHECK_READS - spent[0], spent);
            if (answer == GuardedPattern.Answer.NOT_TESTED) {
                complete = false;
                break;
            }
            if (answer == GuardedPattern.Answer.MATCH) {
                matching.add(name);
            }
        }
        Collections.sort(matching);
        return new StageNameCheck(matching, complete);
    }

    public long countFailedBuilds(long fromMs, long toMs, String jobPattern) {
        return countFailedBuilds(fromMs, toMs, jobPattern, Collections.emptySet());
    }

    public long countFailedBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs) {
        return countFailedBuilds(fromMs, toMs, jobPattern, excludedJobs, null);
    }

    /** As above, counting only builds on a branch matching {@code branchPattern}, or all when it is null. */
    public long countFailedBuilds(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                  String branchPattern) {
        return countFailedBuilds(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public long countFailedBuilds(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        return executeCount(fromMs, toMs, jobPattern, "AND +result = 'FAILURE'", scope, branchPattern);
    }

    public double avgLeadTimeMs(long fromMs, long toMs, String jobPattern) {
        return avgLeadTimeMs(fromMs, toMs, jobPattern, Collections.emptySet());
    }

    public double avgLeadTimeMs(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs) {
        return avgLeadTimeMs(fromMs, toMs, jobPattern, excludedJobs, null);
    }

    /**
     * Average lead time of the successful builds in the window, as the time from the earliest
     * commit that build deployed until it finished. A changelog only lists what changed since
     * the build before, so a commit first built by a build that failed or was aborted is in
     * that build's changelog, not in the deploying one's. Every build since the job's previous
     * success therefore counts toward the next success. Only builds on a production branch
     * take part when {@code branchPattern} is set.
     */
    public double avgLeadTimeMs(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                String branchPattern) {
        return avgLeadTimeMs(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public double avgLeadTimeMs(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        List<long[]> leadTimes = leadTimes(fromMs, toMs, jobPattern, scope, branchPattern);
        return leadTimes.stream().mapToLong(row -> row[1]).average().orElse(0);
    }

    /**
     * The lead time of each successful build in the window, as {@code [build start, lead time]},
     * worked out as {@link #avgLeadTimeMs(long, long, String, Set, String)} describes.
     */
    public List<long[]> leadTimes(long fromMs, long toMs, String jobPattern, Set<String> excludedJobs,
                                  String branchPattern) {
        return leadTimes(fromMs, toMs, jobPattern, JobScope.excluding(excludedJobs), branchPattern);
    }

    /** As above, over the jobs in scope. */
    public List<long[]> leadTimes(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern) {
        return leadTimes(null, fromMs, toMs, jobPattern, scope, branchPattern, null).rows();
    }

    /**
     * As above, with only production deployments as {@link #countStageDeployments} finds them
     * ending a lead time, or every successful build when {@code stagePattern} is null. A build
     * that deployed nothing passes its commits on to the next deployment, as a failed one does.
     * A build not checked against the pattern yet may have deployed, so the deployment after it
     * adds no lead time, and the result counts such builds before the period by job.
     */
    public LeadTimes leadTimes(long fromMs, long toMs, String jobPattern, JobScope scope, String branchPattern,
                               String stagePattern) {
        return leadTimes(null, fromMs, toMs, jobPattern, scope, branchPattern, stagePattern);
    }

    /**
     * As above, for the job of exactly this name, which reads only that job's builds. The
     * pattern and the scope still apply, so they have to let that job through.
     */
    public List<long[]> leadTimesOfJob(String jobName, long fromMs, long toMs, String jobPattern, JobScope scope,
                                       String branchPattern) {
        return leadTimes(jobName, fromMs, toMs, jobPattern, scope, branchPattern, null).rows();
    }

    /** As above, with only production deployments ending a lead time when {@code stagePattern} is set. */
    public LeadTimes leadTimesOfJob(String jobName, long fromMs, long toMs, String jobPattern, JobScope scope,
                                    String branchPattern, String stagePattern) {
        return leadTimes(jobName, fromMs, toMs, jobPattern, scope, branchPattern, stagePattern);
    }

    private LeadTimes leadTimes(String jobName, long fromMs, long toMs, String jobPattern, JobScope scope,
                                String branchPattern, String stagePattern) {
        boolean filtered = jobPattern != null && !".*".equals(jobPattern);
        return read(conn -> {
            StageMarks match = stagePattern == null ? null : stageMarks(conn, stagePattern);
            String sql = leadTimesSql(jobName != null, filtered, scope, branchPattern, match);
            LeadTimes rows = new LeadTimes();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                int index = 1;
                if (jobName != null) {
                    ps.setString(index++, jobName);
                }
                ps.setLong(index++, fromMs);
                ps.setLong(index++, toMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                if (filtered) {
                    ps.setString(index++, jobPattern);
                }
                index = scope.bind(ps, index);
                index = bind(match, ps, index);
                ps.setLong(index++, fromMs);
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                index = bind(match, ps, index);
                index = bind(match, ps, index);
                ps.setLong(index++, toMs);
                if (branchPattern != null) {
                    ps.setString(index, branchPattern);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    foldLeadTimes(rs, fromMs, toMs, rows.rows, rows.pendingBefore);
                }
            } catch (SQLException e) {
                if (!patternFailed(e)) {
                    throw e;
                }
                LOGGER.log(Level.FINE, "lead time query failed", e);
            }
            return rows;
        });
    }

    /**
     * The builds lead time needs, and no others: the jobs with a success in the window, and of
     * each, every build from its last success before the window to the end of the window, with
     * that build's own earliest commit, in the order the builds ran. The success before a
     * deployment in the window is never earlier than that last success, so every build a
     * deployment counts is read. Each step searches an index, so the cost follows the period
     * rather than the size of the store. The unary plus keeps SQLite off idx_builds_result.
     */
    static String leadTimesSql(boolean byName, boolean filtered, JobScope scope, String branchPattern) {
        return leadTimesSql(byName, filtered, scope, branchPattern, null);
    }

    /**
     * As above. With {@code match} set, a success is a build whose production deployment passed,
     * and the fourth column says SUCCESS only for such a build, so the others pass their commits
     * on, and PENDING for a build not checked against the pattern yet.
     */
    static String leadTimesSql(boolean byName, boolean filtered, JobScope scope, String branchPattern,
                               StageMarks match) {
        return jobsAndStarts(byName, filtered, scope, branchPattern, match, false)
                + " SELECT b.job_name, b.timestamp, b.duration_ms, "
                + (match == null ? "b.result" : deployedResult("b", match))
                + ","
                + " (SELECT MIN(c.timestamp) FROM commits c WHERE c.build_id = b.id AND c.timestamp > 0)"
                + " FROM starts st INNER JOIN builds b ON b.job_name = st.job_name"
                + " AND b.timestamp >= st.since AND b.timestamp <= ?"
                + branchCondition("b.branch", branchPattern)
                + " ORDER BY b.job_name, b.timestamp, b.id";
    }

    /**
     * The jobs with a success in the window, or with {@code match} set a successful production
     * deployment, and for each the start of its last one before the window, as {@code jobs} and
     * {@code starts}. Lead time and the failures open at the start of the window both begin here.
     */
    /**
     * A success settles a job when no newer tracked build had finished before it ended: it was the
     * newest finished build at that moment, so older builds finishing after it change nothing and
     * the walk can start there. Only newer builds starting while it ran can unsettle it, which
     * bounds this check by its own run.
     */
    private static String settlingCondition(String branchPattern, StageMarks match) {
        return " AND NOT EXISTS (SELECT 1 FROM builds n WHERE n.job_name = s.job_name"
                + " AND n.timestamp >= s.timestamp AND n.timestamp < s.timestamp + s.duration_ms"
                + " AND (n.timestamp > s.timestamp OR n.build_number > s.build_number)"
                + " AND n.timestamp + n.duration_ms < s.timestamp + s.duration_ms"
                + branchCondition("n.branch", branchPattern)
                + (match == null ? " AND +n.result IN ('SUCCESS', 'FAILURE')"
                        : " AND " + deployedResult("n", match) + " IN ('SUCCESS', 'FAILURE')")
                + ")";
    }

    private static String jobsAndStarts(boolean byName, boolean filtered, JobScope scope, String branchPattern,
            StageMarks match, boolean settling) {
        return "WITH jobs AS (SELECT DISTINCT job_name FROM builds WHERE "
                + (byName ? "job_name = ? AND " : "")
                + "timestamp BETWEEN ? AND ?" + succeeded("result", match)
                + branchCondition("branch", branchPattern)
                + (filtered ? " AND job_name REGEXP ?" : "")
                + scope.condition("job_name")
                + deployedSuccessfully("builds", match) + "),"
                + " starts AS (SELECT j.job_name, COALESCE((SELECT s.timestamp FROM builds s"
                + " WHERE s.job_name = j.job_name AND s.timestamp < ?" + succeeded("s.result", match)
                + branchCondition("s.branch", branchPattern)
                + deployedSuccessfully("s", match)
                + (settling ? settlingCondition(branchPattern, match) : "")
                + " ORDER BY s.timestamp DESC" + (settling ? ", s.build_number DESC" : "") + " LIMIT 1), " + Long.MIN_VALUE + ") AS since FROM jobs j)";
    }

    /**
     * Walks each job's builds in order, keeping the earliest commit since its last success, and
     * adds a lead time for every success in the window that has one. A success ends the
     * deployment, so the builds after it start the next. A build not checked against Production
     * Stage Pattern yet may have been a deployment, so the success after it adds none, and those
     * before the window are counted by job in {@code pendingBefore}.
     */
    private static void foldLeadTimes(ResultSet rs, long fromMs, long toMs, List<long[]> rows,
                                      Map<String, Integer> pendingBefore) throws SQLException {
        String job = null;
        long earliestCommit = 0;
        boolean anyCommit = false;
        boolean unsure = false;
        while (rs.next()) {
            String name = rs.getString(1);
            if (!name.equals(job)) {
                job = name;
                anyCommit = false;
                unsure = false;
            }
            long start = rs.getLong(2);
            long commit = rs.getLong(5);
            if (!rs.wasNull() && (!anyCommit || commit < earliestCommit)) {
                earliestCommit = commit;
                anyCommit = true;
            }
            String result = rs.getString(4);
            if (PENDING.equals(result)) {
                unsure = true;
                if (start < fromMs) {
                    pendingBefore.merge(name, 1, Integer::sum);
                }
            } else if ("SUCCESS".equals(result)) {
                if (anyCommit && !unsure && start >= fromMs && start <= toMs) {
                    rows.add(new long[] {start, start + rs.getLong(3) - earliestCommit});
                }
                anyCommit = false;
                unsure = false;
            }
        }
    }

    /**
     * Lead times as {@code [start of the deployment, lead time]}, and by job the builds before the
     * period that were not checked against Production Stage Pattern yet and that a lead time in
     * the period could have started from.
     */
    public static final class LeadTimes {
        private final List<long[]> rows = new ArrayList<>();
        private final HashMap<String, Integer> pendingBefore = new HashMap<>();

        /** The lead times, in the order the deployments ran. */
        public List<long[]> rows() {
            return Collections.unmodifiableList(rows);
        }

        /** By job, the builds before the period not checked yet. */
        public Map<String, Integer> pendingBefore() {
            return Collections.unmodifiableMap(pendingBefore);
        }
    }

    public List<JobStats> getJobStats(long fromMs, long toMs, int limit, String orderBy) {
        return getJobStats(fromMs, toMs, limit, orderBy, Collections.emptySet());
    }

    /** Over the builds that finished with a result, as {@link #countFinishedBuilds} counts them. */
    public List<JobStats> getJobStats(long fromMs, long toMs, int limit, String orderBy, Set<String> excludedJobs) {
        return getJobStats(fromMs, toMs, limit, orderBy, JobScope.excluding(excludedJobs));
    }

    /** As above, over the jobs in scope. */
    public List<JobStats> getJobStats(long fromMs, long toMs, int limit, String orderBy, JobScope scope) {
        if (!ALLOWED_ORDER_BY.contains(orderBy)) {
            LOGGER.warning("Rejected invalid orderBy: " + orderBy);
            return Collections.emptyList();
        }
        String sql = "SELECT job_name, COUNT(*) as total, "
                + "AVG(duration_ms) as avg_dur, "
                + "SUM(CASE WHEN result = 'FAILURE' THEN 1 ELSE 0 END) as failures, "
                + "SUM(CASE WHEN result = 'FAILURE' THEN 1.0 ELSE 0 END) / COUNT(*) as failure_rate "
                + "FROM builds WHERE timestamp BETWEEN ? AND ?" + finished("result")
                + scope.condition("job_name")
                + " GROUP BY job_name ORDER BY " + orderBy + " LIMIT ?";
        return read(conn -> {
            List<JobStats> results = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, fromMs);
                ps.setLong(2, toMs);
                ps.setInt(scope.bind(ps, 3), limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        results.add(new JobStats(
                                rs.getString("job_name"),
                                rs.getInt("total"),
                                rs.getDouble("avg_dur"),
                                rs.getInt("failures")
                        ));
                    }
                }
            }
            return results;
        });
    }

    public List<StageStats> getStageStats(long fromMs, long toMs, int limit, String orderBy) {
        return getStageStats(fromMs, toMs, limit, orderBy, Collections.emptySet());
    }

    /** Over the stages that finished with a result, of builds that finished with one. */
    public List<StageStats> getStageStats(long fromMs, long toMs, int limit, String orderBy, Set<String> excludedJobs) {
        return getStageStats(fromMs, toMs, limit, orderBy, JobScope.excluding(excludedJobs));
    }

    /** As above, over the jobs in scope. */
    public List<StageStats> getStageStats(long fromMs, long toMs, int limit, String orderBy, JobScope scope) {
        if (!ALLOWED_ORDER_BY.contains(orderBy)) {
            LOGGER.warning("Rejected invalid orderBy: " + orderBy);
            return Collections.emptyList();
        }
        String sql = "SELECT s.stage_name, COUNT(*) as total, "
                + "AVG(s.duration_ms) as avg_dur, "
                + "SUM(CASE WHEN s.result = 'FAILURE' THEN 1 ELSE 0 END) as failures, "
                + "SUM(CASE WHEN s.result = 'FAILURE' THEN 1.0 ELSE 0 END) / COUNT(*) as failure_rate "
                + "FROM stages s INNER JOIN builds b ON s.build_id = b.id "
                + "WHERE b.timestamp BETWEEN ? AND ?" + finished("b.result") + finished("s.result")
                + scope.condition("b.job_name")
                + " GROUP BY s.stage_name ORDER BY " + orderBy + " LIMIT ?";
        return read(conn -> {
            List<StageStats> results = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, fromMs);
                ps.setLong(2, toMs);
                ps.setInt(scope.bind(ps, 3), limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        results.add(new StageStats(
                                rs.getString("stage_name"),
                                rs.getInt("total"),
                                rs.getDouble("avg_dur"),
                                rs.getInt("failures")
                        ));
                    }
                }
            }
            return results;
        });
    }

    /**
     * Counts the builds of a period. A condition on result in extraWhere is written +result, so
     * SQLite reads the period through idx_builds_timestamp rather than every build with that result.
     */
    private long executeCount(long fromMs, long toMs, String jobPattern, String extraWhere,
                              JobScope scope, String branchPattern) {
        boolean filtered = jobPattern != null && !".*".equals(jobPattern);
        String sql = "SELECT COUNT(*) FROM builds WHERE timestamp BETWEEN ? AND ?"
                + (filtered ? " AND job_name REGEXP ?" : "")
                + branchCondition("branch", branchPattern)
                + " " + extraWhere
                + scope.condition("job_name");
        return read(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, fromMs);
                ps.setLong(2, toMs);
                int index = 3;
                if (filtered) {
                    ps.setString(index++, jobPattern);
                }
                if (branchPattern != null) {
                    ps.setString(index++, branchPattern);
                }
                scope.bind(ps, index);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException e) {
                if (!patternFailed(e)) {
                    throw e;
                }
                LOGGER.log(Level.FINE, "Count query failed", e);
                return 0L;
            }
        });
    }

    /**
     * SQL fragment keeping the rows that finished with a result: SUCCESS, UNSTABLE or FAILURE.
     * The unary plus keeps SQLite off idx_builds_result, so a period is still read through
     * idx_builds_timestamp rather than every finished build kept.
     */
    private static String finished(String column) {
        return " AND +" + column + " IN ('SUCCESS', 'UNSTABLE', 'FAILURE')";
    }

    /**
     * SQL fragment keeping builds whose branch matches the pattern, with one bind variable for
     * it. A build with no branch is kept: nothing says it came from a branch that is not
     * production, and a deploy job without SCM has none. Empty when there is no pattern.
     */
    private static String branchCondition(String column, String branchPattern) {
        if (branchPattern == null) return "";
        return " AND (" + column + " IS NULL OR " + column + " = '' OR " + column + " REGEXP ?)";
    }

    /**
     * Whether a query failed on a pattern that does not compile, such as a branch pattern set
     * without the form, which checks it. The database could be read, so such a query answers the
     * rows it read before the pattern failed, and the database is not taken for unreadable.
     */
    private static boolean patternFailed(SQLException e) {
        String message = e.getMessage();
        return message != null && message.contains(PatternSyntaxException.class.getName());
    }

    /**
     * Whether a build's branch passes the same test as {@link #branchCondition}, for the
     * metrics that are worked out row by row.
     */
    public static boolean isOnBranch(BuildRecord build, String branchPattern) {
        return branchPattern == null || build.branch == null || build.branch.isEmpty()
                || build.branch.matches(branchPattern);
    }

    /**
     * Moves a job's records to its new name. Rows already stored under the new name
     * belong to a job that is gone, since the name was free until now, so they are
     * detached first, in the same transaction, instead of being merged into this
     * job's history or making the rename fail on the unique key.
     *
     * @return whether the rename went through; a failed one is rolled back and logged here
     */
    public boolean renameJob(String oldName, String newName) {
        long now = System.currentTimeMillis();
        boolean[] changed = new boolean[1];
        try {
            int moved = writeRetryingWhenBusy(conn -> {
                conn.setAutoCommit(false);
                try (PreparedStatement detach = conn.prepareStatement(
                             "UPDATE builds SET job_name = job_name || ? WHERE job_name = ?");
                     PreparedStatement rename = conn.prepareStatement(
                             "UPDATE builds SET job_name = ? WHERE job_name = ?")) {
                    detach.setString(1, DELETED_MARKER + now);
                    detach.setString(2, newName);
                    int detached = detach.executeUpdate();
                    rename.setString(1, newName);
                    rename.setString(2, oldName);
                    int updated = rename.executeUpdate();
                    // a job that recorded a stage keeps that under its new name
                    updateStaged(conn, "UPDATE OR REPLACE staged_jobs SET name = name || ? WHERE name = ?",
                            DELETED_MARKER + now, newName);
                    updateStaged(conn, "UPDATE OR REPLACE staged_jobs SET name = ? WHERE name = ?", newName, oldName);
                    conn.commit();
                    changed[0] = detached + updated > 0;
                    return updated;
                } catch (SQLException e) {
                    conn.rollback();
                    throw e;
                }
            });
            LOGGER.fine("Renamed " + moved + " build records from " + oldName + " to " + newName);
            if (changed[0]) {
                // the new names have no answer for Production Stage Pattern yet
                classifier.jobsRenamed();
            }
            return true;
        } catch (SQLException e) {
            logFailedWrite("Failed to rename job: " + oldName + " -> " + newName, e);
            return false;
        }
    }

    /**
     * Marks records of a deleted job. Jenkins refuses '@' in a name a user types, but a branch
     * job is named after its branch and may hold '@', even this whole marker.
     */
    public static final String DELETED_MARKER = "@deleted-";

    /**
     * Detaches the records of a deleted job, and of everything below it when it
     * was a folder, from the job name. The history stays in the totals that
     * administrators and the scheduled export see, but a new job created under
     * the same name starts empty instead of inheriting it.
     */
    public void detachDeletedJob(String fullName, long deletedAtMs) {
        // the names below it sort from fullName/ up to fullName0, '0' being the character after '/',
        // so an index on job_name reads them as a range
        String where = " WHERE %1$s = ? OR (%1$s >= ? AND %1$s < ?)";
        try {
            int updated = writeRetryingWhenBusy(conn -> {
                conn.setAutoCommit(false);
                int detached;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE builds SET job_name = job_name || ?" + String.format(where, "job_name"))) {
                    ps.setString(1, DELETED_MARKER + deletedAtMs);
                    ps.setString(2, fullName);
                    ps.setString(3, fullName + "/");
                    ps.setString(4, fullName + "0");
                    detached = ps.executeUpdate();
                }
                updateStaged(conn, "UPDATE OR REPLACE staged_jobs SET name = name || ?" + String.format(where, "name"),
                        DELETED_MARKER + deletedAtMs, fullName, fullName + "/", fullName + "0");
                conn.commit();
                return detached;
            });
            LOGGER.fine("Detached " + updated + " build records of deleted job " + fullName);
            if (updated > 0) {
                classifier.jobsRenamed();
            }
        } catch (SQLException e) {
            logFailedWrite("Failed to detach records of deleted job: " + fullName, e);
        }
    }

    private static final int BUSY_ATTEMPTS = 3;

    /**
     * Runs a write, trying again when another writer kept the database locked for
     * longer than busy_timeout. Used for the writes that keep a job's history tied
     * to the right name, where giving up leaves the history under a stale name.
     */
    private int writeRetryingWhenBusy(Write<Integer> write) throws SQLException {
        for (int attempt = 1; ; attempt++) {
            try {
                return write(write, attempt < BUSY_ATTEMPTS);
            } catch (SQLException e) {
                if (attempt >= BUSY_ATTEMPTS || !isBusy(e)) {
                    throw e;
                }
                LOGGER.fine("Database busy, trying again (" + attempt + "/" + BUSY_ATTEMPTS + ")");
                try {
                    Thread.sleep(250L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    static boolean isBusy(SQLException e) {
        return e instanceof org.sqlite.SQLiteException
                && (((org.sqlite.SQLiteException) e).getResultCode().code & 0xFF)
                        == org.sqlite.SQLiteErrorCode.SQLITE_BUSY.code;
    }

    // === Maintenance ===

    public void cleanup(long retainAfterTimestamp) {
        try {
            write(conn -> {
                deleteOlderThan(conn, retainAfterTimestamp);
                return null;
            });
            // the answers of names only the deleted rows had can go
            classifier.rowsDeleted();
            LOGGER.info("Pipeline DORA Metrics: old data cleaned up");
        } catch (SQLException e) {
            logFailedWrite("Failed to cleanup old metrics", e);
        }
    }

    private static void deleteOlderThan(Connection conn, long retainAfterTimestamp) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM commits WHERE build_id IN (SELECT id FROM builds WHERE timestamp < ?)")) {
            ps.setLong(1, retainAfterTimestamp);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM stages WHERE build_id IN (SELECT id FROM builds WHERE timestamp < ?)")) {
            ps.setLong(1, retainAfterTimestamp);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "DELETE FROM builds WHERE timestamp < ?")) {
            ps.setLong(1, retainAfterTimestamp);
            ps.executeUpdate();
        }

        // Rows whose build is gone entirely. Retention looks children up through their
        // parent, so anything orphaned by an older version of this plugin was never
        // reachable and would sit there for good.
        try (Statement stmt = conn.createStatement()) {
            int stages = stmt.executeUpdate(
                    "DELETE FROM stages WHERE build_id NOT IN (SELECT id FROM builds)");
            int commits = stmt.executeUpdate(
                    "DELETE FROM commits WHERE build_id NOT IN (SELECT id FROM builds)");
            if (stages > 0 || commits > 0) {
                LOGGER.info("Pipeline DORA Metrics: removed " + stages + " orphaned stage rows and "
                        + commits + " orphaned commit rows");
            }
        }
    }

    // === Record types ===

    public static class BuildRecord {
        public final long id;
        public final String jobName;
        public final int buildNumber;
        public final long timestamp;
        public final long durationMs;
        public final String result;
        public final String triggerType;
        public final String branch;

        public BuildRecord(long id, String jobName, int buildNumber, long timestamp,
                           long durationMs, String result, String triggerType, String branch) {
            this.id = id;
            this.jobName = jobName;
            this.buildNumber = buildNumber;
            this.timestamp = timestamp;
            this.durationMs = durationMs;
            this.result = result;
            this.triggerType = triggerType;
            this.branch = branch;
        }

        public static BuildRecord fromResultSet(ResultSet rs) throws SQLException {
            return new BuildRecord(
                    rs.getLong("id"), rs.getString("job_name"), rs.getInt("build_number"),
                    rs.getLong("timestamp"), rs.getLong("duration_ms"), rs.getString("result"),
                    rs.getString("trigger_type"), rs.getString("branch"));
        }

        public boolean isSuccess() { return "SUCCESS".equals(result); }
        public boolean isFailure() { return "FAILURE".equals(result); }
    }

    public static class StageRecord {
        public final long id;
        public final long buildId;
        public final String stageName;
        public final long durationMs;
        public final String result;

        public StageRecord(long id, long buildId, String stageName, long durationMs, String result) {
            this.id = id;
            this.buildId = buildId;
            this.stageName = stageName;
            this.durationMs = durationMs;
            this.result = result;
        }
    }

    public static class JobStats {
        public final String jobName;
        public final int buildCount;
        public final double avgDurationMs;
        public final int failureCount;

        public JobStats(String jobName, int buildCount, double avgDurationMs, int failureCount) {
            this.jobName = jobName;
            this.buildCount = buildCount;
            this.avgDurationMs = avgDurationMs;
            this.failureCount = failureCount;
        }
    }

    public static class StageStats {
        public final String stageName;
        public final int totalRuns;
        public final double avgDurationMs;
        public final int failureCount;

        public StageStats(String stageName, int totalRuns, double avgDurationMs, int failureCount) {
            this.stageName = stageName;
            this.totalRuns = totalRuns;
            this.avgDurationMs = avgDurationMs;
            this.failureCount = failureCount;
        }
    }
}
