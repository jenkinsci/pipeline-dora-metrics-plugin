package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import io.jenkins.plugins.dorametrics.util.Period;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A stage name is build data that any Jenkinsfile author chooses. A very long one, one with a
 * newline, or a pattern with a repeated group must leave the overview quick and working. The bound
 * is loose, so a slow machine passes. These overviews take tens of milliseconds.
 */
@WithJenkins
class LongStageNameTest {

    private static final long HOUR = 3_600_000L;
    /** The most one overview may take here. */
    private static final long BOUND_MS = 3000;

    @BeforeEach
    void setUp(JenkinsRule j) {
        MetricsStore.setInstance(null);
        ProbeBuilds.record(MetricsStore.getInstance(), System.currentTimeMillis() - 3 * HOUR);
    }

    /** The overview of 30 days in stage mode, twice, each under the bound, with {@code name} stored as a stage. */
    private static JSONObject overview(String name, String pattern) throws Exception {
        ProbeBuilds.build(MetricsStore.getInstance(), "ci", 1, System.currentTimeMillis() - 2 * HOUR, "SUCCESS",
                "Build=SUCCESS", name + "=SUCCESS");
        JSONObject settings = new JSONObject();
        settings.put("deploymentsFromProductionStage", true);
        settings.put("productionStagePattern", pattern);
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, settings);
        // the background check tests each name once, and the reads only join its answers
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> ProbeBuilds.classifyNow(MetricsStore.getInstance()));
        Period period = DoraApiAction.parsePeriod("30", null, null, "UTC", DoraApiAction.DEFAULT_DAYS);
        // the bound stops a run that would otherwise take minutes
        return assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            JSONObject json = null;
            for (int read = 0; read < 2; read++) {
                long start = System.nanoTime();
                json = DoraApiAction.overviewJson(period);
                long ms = (System.nanoTime() - start) / 1_000_000;
                System.out.println("overview " + (read + 1) + " in stage mode took " + ms + " ms with a stage name of "
                        + name.length() + " characters and " + pattern);
                assertTrue(ms < BOUND_MS, "overview " + (read + 1) + " took " + ms + " ms with a stage name of "
                        + name.length() + " characters");
            }
            return json;
        });
    }

    @Test
    void aStageNameOf60000CharactersLeavesTheOverviewQuick() throws Exception {
        JSONObject json = overview("deploy".repeat(10_000), "(?i).*deploy.*prod.*");
        assertEquals("production_stage", json.getString("deployments_from"));
        assertTrue(json.getJSONObject("deployment_frequency").getDouble("raw_value") > 0, json.toString());
    }

    @Test
    void aLongStageNameWithANewlineLeavesTheOverviewQuick() throws Exception {
        JSONObject json = overview("deploy".repeat(300) + "prod".repeat(300) + "\n", "(?i).*deploy.*prod.*");
        assertEquals("production_stage", json.getString("deployments_from"));
    }

    @Test
    void aPatternWithARepeatedGroupOnALongStageNameLeavesTheOverviewWorking() throws Exception {
        JSONObject json = overview("deploy ".repeat(20_000), "(?i)(deploy\\s*)+(to\\s*)?prod.*");
        assertEquals("production_stage", json.getString("deployments_from"));
    }
}
