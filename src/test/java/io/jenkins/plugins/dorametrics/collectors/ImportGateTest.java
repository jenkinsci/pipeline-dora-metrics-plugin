package io.jenkins.plugins.dorametrics.collectors;

import hudson.model.FreeStyleProject;
import hudson.model.TaskListener;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * An import against a database that cannot be written stops at the first build it cannot write
 * instead of loading and failing every build kept, and the hourly first import waits.
 */
@WithJenkins
class ImportGateTest {

    private JenkinsRule j;
    private Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        dir = j.jenkins.getRootDir().toPath().resolve("gate-store");
        Files.createDirectories(dir);
        MetricsStore.setInstance(TestStores.at(dir));
    }

    @AfterEach
    void tearDown() {
        makeWritable();
        MetricsStore.setInstance(null);
    }

    /** SQLite created the -shm file with the database file's mode while it was read-only. */
    private void makeWritable() {
        for (String name : new String[] {"metrics.db", "metrics.db-wal", "metrics.db-shm"}) {
            dir.resolve(name).toFile().setWritable(true);
        }
    }

    /** Five builds the listener did not record, so an import has five to write. */
    private void fiveUnrecordedBuilds() throws Exception {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setExcludedJobPattern("app");
        FreeStyleProject app = j.createFreeStyleProject("app");
        for (int i = 0; i < 5; i++) {
            j.buildAndAssertSuccess(app);
        }
        config.setExcludedJobPattern("");
    }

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

    @Test
    void importHistoryStopsAtTheFirstBuildItCannotWrite() throws Exception {
        fiveUnrecordedBuilds();
        makeReadOnly();

        BuildHistoryImporter.Result result = BuildHistoryImporter.importHistory(30);

        assertNotNull(result);
        assertEquals(1, result.failed, "one failure is enough to know: " + result);
        assertFalse(result.completed, "the run did not walk everything");
        assertNotNull(result.error, "the dashboard says why");
        assertFalse(result.error.contains(dir.toString()), result.error);
        assertFalse(result.error.toUpperCase(java.util.Locale.ROOT).contains("SQLITE"), result.error);
        assertFalse(HistoryImportTask.shouldMarkDone(result));
    }

    @Test
    void importsTriedDuringAnOutageDoNotCountTheLostBuildsAgain() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.buildAndAssertSuccess(app);
        makeReadOnly();
        MetricsStore store = MetricsStore.existingInstance();
        j.buildAndAssertSuccess(app);
        j.buildAndAssertSuccess(app);
        assertEquals(2, store.health().buildsNotRecorded(), "two builds finished while it failed");

        for (int i = 0; i < 2; i++) {
            BuildHistoryImporter.Result result = BuildHistoryImporter.importHistory(30);
            assertEquals(1, result.failed, "the import tried one of the lost builds: " + result);
            assertEquals(2, store.health().buildsNotRecorded(), "still the same two builds, after import " + (i + 1));
        }

        makeWritable();
        assertTrue(store.insertBuild("other", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        assertEquals(2, BuildHistoryImporter.importHistory(30).recorded);
        assertEquals(0, store.health().buildsNotRecorded());
    }

    @Test
    void theHourlyImportWaitsWhileTheDatabaseFails() throws Exception {
        fiveUnrecordedBuilds();
        // a run that wrote nothing resets the counters, so what follows is this test's alone
        DoraGlobalConfiguration.get().setExcludedJobPattern("app");
        BuildHistoryImporter.importHistory(30);
        DoraGlobalConfiguration.get().setExcludedJobPattern("");
        makeReadOnly();
        MetricsStore store = MetricsStore.existingInstance();
        assertEquals(-1, store.insertBuild("other", 1, 1000, 10, "SUCCESS", "SCM", "main"));
        assertTrue(store.health().isFailing());
        int failedWrites = store.health().writeOutage().failures;
        String lastRun = String.valueOf(BuildHistoryImporter.getLastResult());

        HistoryImportTask task = Jenkins.get().getExtensionList(HistoryImportTask.class).get(0);
        task.execute(TaskListener.NULL);

        // an import that ran would have tried a write, and left counters of its own
        assertEquals(failedWrites, store.health().writeOutage().failures, "no write was tried");
        assertEquals(lastRun, String.valueOf(BuildHistoryImporter.getLastResult()), "no import ran");
        assertFalse(DoraGlobalConfiguration.get().isHistoryImportDone());

        // once writes work again the next hour imports them
        makeWritable();
        assertTrue(MetricsStore.existingInstance().insertBuild("other", 1, 1000, 10, "SUCCESS", "SCM", "main") > 0);
        task.execute(TaskListener.NULL);
        assertEquals(5, MetricsStore.existingInstance().getBuilds("app", 0, Long.MAX_VALUE).size());
        assertTrue(DoraGlobalConfiguration.get().isHistoryImportDone());
    }
}
