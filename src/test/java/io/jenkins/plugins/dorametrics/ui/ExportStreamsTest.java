package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The export writes builds as it reads them, without loading the whole period first. */
@WithJenkins
class ExportStreamsTest {

    private JenkinsRule j;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void theExportAnswersWithoutLoadingThePeriod() throws Exception {
        MetricsStore writer = TestStores.at(dir);
        long now = System.currentTimeMillis();
        for (int i = 1; i <= 5; i++) {
            writer.insertBuild("app", i, now - i * 3_600_000L, 1000, "SUCCESS", "SCM", "main");
        }
        writer.close();
        MetricsStore.setInstance(TestStores.withoutWholePeriodReads(dir));

        String csv = j.createWebClient().goTo("dora-api/export?format=csv", "text/csv")
                .getWebResponse().getContentAsString();
        assertEquals(6, csv.split("\n").length, csv);

        JSONObject json = JSONObject.fromObject(j.createWebClient().goTo("dora-api/export", "application/json")
                .getWebResponse().getContentAsString());
        assertEquals(5, json.getInt("total_builds"));
        assertEquals(5, json.getJSONArray("builds").size());
    }
}
