package io.jenkins.plugins.dorametrics.store;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.collectors.BuildHistoryImporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** A read that fails ends the import with the reason, rather than counting a failed job and walking on. */
@WithJenkins
class ImportStopsOnFailedReadTest {

    @AfterEach
    void tearDown() {
        MetricsStore.setInstance(null);
    }

    @Test
    void aReadThatFailsStopsTheImport(JenkinsRule j) throws Exception {
        DoraGlobalConfiguration.get().setExcludedJobPattern("app-.*");
        j.buildAndAssertSuccess(j.createFreeStyleProject("app-one"));
        j.buildAndAssertSuccess(j.createFreeStyleProject("app-two"));
        DoraGlobalConfiguration.get().setExcludedJobPattern("");
        Path dir = j.jenkins.getRootDir().toPath().resolve("unreadable");
        Files.createDirectories(dir);
        MetricsStore.setInstance(new MetricsStore("jdbc:sqlite:" + dir.resolve("metrics.db")) {
            @Override
            public List<BuildRecord> getBuilds(String jobName, long fromTimestamp, long toTimestamp) {
                throw new StoreUnavailableException(new SQLException("disk I/O error"));
            }
        });

        BuildHistoryImporter.Result result = BuildHistoryImporter.importHistory(30);

        assertFalse(result.completed);
        assertEquals(StoreUnavailableException.MESSAGE, result.error);
        assertEquals(1, result.jobs, "stopped at the first job");
        assertEquals(0, result.failed + result.recorded);
    }
}
