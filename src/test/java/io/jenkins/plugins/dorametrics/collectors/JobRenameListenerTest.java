package io.jenkins.plugins.dorametrics.collectors;

import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.LogRecorder;

import java.nio.file.Path;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The log says a renamed job's data moved only when it did. */
class JobRenameListenerTest {

    @TempDir
    Path dir;

    private final LogRecorder logs = new LogRecorder().record(JobRenameListener.class, Level.INFO).capture(10);

    @AfterEach
    void tearDown() {
        MetricsStore.setInstance(null);
        logs.close();
    }

    @Test
    void aRenameThatWentThroughIsLogged() {
        MetricsStore store = TestStores.at(dir);
        MetricsStore.setInstance(store);
        store.insertBuild("old", 1, 1000, 10, "SUCCESS", "SCM", "main");

        new JobRenameListener().onLocationChanged(null, "old", "new");

        assertEquals("new", store.getAllBuilds(0, Long.MAX_VALUE).get(0).jobName);
        assertTrue(logs.getMessages().contains("DORA Metrics: renamed job data from old to new"), logs.getMessages().toString());
    }

    @Test
    void aRenameThatFailedIsNotLoggedAsDone() throws Exception {
        MetricsStore store = TestStores.withoutBuildsTable(dir);
        MetricsStore.setInstance(store);

        assertFalse(store.renameJob("old", "new"));
        new JobRenameListener().onLocationChanged(null, "old", "new");

        assertTrue(logs.getMessages().stream().noneMatch(m -> m.contains("renamed job data")), logs.getMessages().toString());
    }

    @Test
    void aRenameWithNoStoredBuildsIsNotLogged() {
        MetricsStore store = TestStores.at(dir);
        MetricsStore.setInstance(store);

        new JobRenameListener().onLocationChanged(null, "missing-old", "missing-new");

        assertTrue(logs.getMessages().stream().noneMatch(m -> m.contains("renamed job data")), logs.getMessages().toString());
    }
}
