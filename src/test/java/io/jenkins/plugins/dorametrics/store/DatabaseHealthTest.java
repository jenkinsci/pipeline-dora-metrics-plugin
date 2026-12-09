package io.jenkins.plugins.dorametrics.store;

import hudson.ExtensionList;
import hudson.model.AdministrativeMonitor;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import io.jenkins.plugins.dorametrics.collectors.BuildHistoryImporter;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A database that fails is shown to administrators under Manage Jenkins, and to nobody else, until
 * it works again and the builds it missed are imported or cleared. The monitor is looked up by its
 * class name, so these tests also compile and run against a release without it.
 */
@WithJenkins
class DatabaseHealthTest {

    private static final String MONITOR = "io.jenkins.plugins.dorametrics.store.DatabaseHealthMonitor";
    private static final String ALERT = "Pipeline DORA Metrics cannot";

    private JenkinsRule j;
    private Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        dir = j.jenkins.getRootDir().toPath().resolve("health-store");
        Files.createDirectories(dir);
        MetricsStore.setInstance(TestStores.at(dir));
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.MANAGE, Jenkins.READ).everywhere().to("manager")
                .grant(Jenkins.READ, Item.READ).everywhere().to("viewer"));
    }

    @AfterEach
    void tearDown() {
        makeWritable();
        MetricsStore.setInstance(null);
    }

    @Test
    void nothingShowsWhileTheDatabaseWorks() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        assertEquals(1, stored("app"));
        // a constraint on one row says nothing about the database
        assertEquals(-1, MetricsStore.existingInstance().insertBuild(null, 1, 1000, 10, "SUCCESS", "SCM", "main"));

        assertFalse(alertActive(), "no alert for a database that works");
        assertFalse(page("admin", "manage/").contains(ALERT));
        JSONObject database = database();
        assertTrue(database.getBoolean("readable"));
        assertTrue(database.getBoolean("writable"));
        assertEquals(0, database.getInt("builds_not_recorded"));
    }

    @Test
    void buildsThatCannotBeWrittenAreShownToAdministratorsOnly() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);

        try (LogRecorder logs = new LogRecorder().record(MetricsStore.class, Level.WARNING).capture(50)) {
            makeReadOnly();
            j.buildAndAssertSuccess(app);
            j.buildAndAssertSuccess(app);
            assertEquals(1, traces(logs), "one trace for the outage, not one per build: " + logs.getMessages());
        }
        assertEquals(1, stored("app"), "the store refuses writes, so the two builds are missing");
        assertTrue(alertActive());

        String admin = page("admin", "manage/");
        assertTrue(admin.contains(ALERT + " write to its database"), admin);
        assertTrue(admin.contains(dir.toString()) || admin.contains("metrics.db"), "where the database is");
        assertTrue(admin.contains("readonly database"), "the SQLite error");
        assertTrue(admin.contains("2 builds were not recorded"), admin);
        assertTrue(admin.contains("It is picked up again without a restart."), "a moved file needs no restart");
        assertTrue(admin.contains("jenkins-alert-danger"));
        assertFalse(admin.contains("/clear"), "nothing to clear while it fails");

        JSONObject database = database();
        assertTrue(database.getBoolean("readable"), "a read-only file still reads");
        assertFalse(database.getBoolean("writable"));
        assertEquals(2, database.getInt("builds_not_recorded"));

        String manager = page("manager", "manage/");
        assertNoDetail(manager);
        assertNoDetail(page("viewer", "dora-metrics/"));
        assertNoDetail(page("viewer", ""));
        assertEquals(403, status("manager", "administrativeMonitor/" + MONITOR + "/"));
        assertEquals(403, status("viewer", "administrativeMonitor/" + MONITOR + "/"));
        assertEquals(403, status("viewer", "dora-api/importStatus"));
    }

    @Test
    void theAlertCannotBeDismissedWhileTheDatabaseFails() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        makeReadOnly();
        j.buildAndAssertSuccess(app);
        assertTrue(page("admin", "manage/").contains(ALERT));

        assertEquals(200, post("admin", "administrativeMonitor/" + MONITOR + "/disable", true));
        assertTrue(alertActive(), "dismissing does not hide a database that fails");
        assertTrue(page("admin", "manage/").contains(ALERT));

        assertEquals(200, post("admin", "administrativeMonitor/" + MONITOR + "/clear", true));
        assertTrue(page("admin", "manage/").contains("1 build was not recorded"), "nor does clearing");
    }

    @Test
    void theCountOutlivesTheOutageUntilAnImportCompletes() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        makeReadOnly();
        j.buildAndAssertSuccess(app);
        makeWritable();
        j.buildAndAssertSuccess(app);
        assertEquals(2, stored("app"), "build 2 is missing, build 3 was written");

        assertTrue(alertActive(), "the database works, but a build is still missing");
        String admin = page("admin", "manage/");
        assertFalse(admin.contains(ALERT), "no longer failing");
        assertTrue(admin.contains("1 build was not recorded"), admin);
        assertTrue(admin.contains("/clear"), "an administrator can clear it");
        JSONObject database = database();
        assertTrue(database.getBoolean("writable"));
        assertEquals(1, database.getInt("builds_not_recorded"));

        BuildHistoryImporter.Result result = BuildHistoryImporter.importHistory(30);
        assertEquals(1, result.recorded);
        assertEquals(3, stored("app"));
        assertFalse(alertActive(), "the import brought the build back");
        assertEquals(0, database().getInt("builds_not_recorded"));
    }

    @Test
    void clearingNeedsAdministerAndACrumb() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        makeReadOnly();
        j.buildAndAssertSuccess(app);
        makeWritable();
        j.buildAndAssertSuccess(app);
        assertTrue(alertActive());
        String clear = "administrativeMonitor/" + MONITOR + "/clear";

        assertEquals(403, post("viewer", clear, true));
        assertEquals(403, post("manager", clear, true));
        assertEquals(403, post("admin", clear, false), "no crumb");
        assertEquals(404, status("admin", clear), "a GET clears nothing");
        assertTrue(alertActive(), "none of those cleared it");

        assertEquals(200, post("admin", clear, true));
        assertFalse(alertActive());
        assertEquals(0, database().getInt("builds_not_recorded"));
    }

    @Test
    void theAlertNeverWaitsOnTheDatabase() throws Exception {
        MetricsStore store = MetricsStore.existingInstance();
        store.writeLockTimeoutMs = 200;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // the first page of a fresh JVM takes seconds to load its classes and views, lock or not
        assertFalse(page("admin", "manage/").contains(ALERT));
        Thread holder = new Thread(() -> {
            try {
                store.holdWriteLockUntil(held, release);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        holder.start();
        try {
            assertTrue(held.await(10, java.util.concurrent.TimeUnit.SECONDS));
            // another write holds the database for longer than the wait, so this build is lost
            assertEquals(-1, store.insertBuild("app", 1, System.currentTimeMillis(), 10, "SUCCESS", "SCM", "main"));
            assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                assertTrue(alertActive());
                String admin = page("admin", "manage/");
                assertTrue(admin.contains(ALERT + " write to its database"), admin);
                assertTrue(admin.contains("1 build was not recorded"));
            }, "Manage Jenkins answers while the database is held");
        } finally {
            release.countDown();
            holder.join(10_000);
        }
        assertTrue(store.insertBuild("app", 2, System.currentTimeMillis(), 10, "SUCCESS", "SCM", "main") > 0);
        assertFalse(page("admin", "manage/").contains(ALERT), "the next write that works ends the outage");
    }

    /** Leaves the database file read-only, so reads work and every write fails, as after a restore with the wrong owner. */
    private void makeReadOnly() throws Exception {
        MetricsStore.existingInstance().close();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"));
             Statement s = c.createStatement()) {
            s.execute("PRAGMA wal_checkpoint(TRUNCATE)");
        }
        assertTrue(dir.resolve("metrics.db").toFile().setWritable(false));
        assumeFalse(Files.isWritable(dir.resolve("metrics.db")), "this user writes read-only files, as root does");
        MetricsStore.setInstance(TestStores.at(dir));
    }

    /**
     * The administrator fixes the permissions; the store keeps running. SQLite created the -shm file
     * with the database file's mode while it was read-only, so that needs fixing too.
     */
    private void makeWritable() {
        for (String name : new String[] {"metrics.db", "metrics.db-wal", "metrics.db-shm"}) {
            dir.resolve(name).toFile().setWritable(true);
        }
    }

    private int stored(String job) {
        return MetricsStore.existingInstance().getBuilds(job, 0, Long.MAX_VALUE).size();
    }

    private static boolean alertActive() {
        for (AdministrativeMonitor m : ExtensionList.lookup(AdministrativeMonitor.class)) {
            if (m.getClass().getName().equals(MONITOR) && m.isEnabled() && m.isActivated()) {
                return true;
            }
        }
        return false;
    }

    private static int traces(LogRecorder logs) {
        int n = 0;
        for (LogRecord r : logs.getRecords()) {
            if (r.getThrown() != null) {
                n++;
            }
        }
        return n;
    }

    private void assertNoDetail(String page) {
        assertFalse(page.contains(ALERT), "no alert");
        assertFalse(page.contains(dir.toString()), "no path");
        assertFalse(page.contains("metrics.db"), "no file name");
        assertFalse(page.toUpperCase(java.util.Locale.ROOT).contains("SQLITE"), "no SQLite text");
        assertFalse(page.contains("readonly database"), "no SQLite text");
    }

    private JSONObject database() throws Exception {
        return JSONObject.fromObject(page("admin", "dora-api/importStatus")).getJSONObject("database");
    }

    private String page(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login(user);
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc.goTo(path, null).getWebResponse().getContentAsString();
    }

    private int status(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login(user);
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc.goTo(path, null).getWebResponse().getStatusCode();
    }

    private int post(String user, String path, boolean crumb) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login(user);
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        WebRequest req = new WebRequest(new URL(j.getURL() + path), HttpMethod.POST);
        if (crumb) {
            wc.addCrumb(req);
        }
        return wc.getPage(req).getWebResponse().getStatusCode();
    }
}
