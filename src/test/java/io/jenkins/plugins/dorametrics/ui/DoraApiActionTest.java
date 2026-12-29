package io.jenkins.plugins.dorametrics.ui;

import hudson.model.RootAction;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import jenkins.model.Jenkins;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class DoraApiActionTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void theJsonExportKeepsAMissingBranchAndTriggerAsNull() throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore.getInstance().insertBuild("no-branch", 1, System.currentTimeMillis() - 60_000L, 1000, "SUCCESS", null, null);

        JSONObject build = JSONObject.fromObject(j.createWebClient().goTo("dora-api/export?format=json", "application/json")
                .getWebResponse().getContentAsString()).getJSONArray("builds").getJSONObject(0);

        assertInstanceOf(JSONNull.class, build.get("branch"), build.toString());
        assertInstanceOf(JSONNull.class, build.get("trigger"), build.toString());
    }

    /**
     * Each metric is named as DORA names it, under the key it always had, whether there is
     * nothing to measure yet or a figure.
     */
    @Test
    void theOverviewNamesEachMetricAsDoraDoesUnderItsKey() throws Exception {
        MetricsStore.setInstance(null);
        j.createFreeStyleProject("app");
        Map<String, String> names = new LinkedHashMap<>();
        names.put("deployment_frequency", "Deployment Frequency");
        names.put("lead_time", "Change Lead Time");
        names.put("mttr", "Failed Deployment Recovery Time");
        names.put("change_failure_rate", "Change Fail Rate");

        JSONObject empty = overview();
        names.forEach((key, name) -> {
            assertEquals(name, empty.getJSONObject(key).getString("name"), key);
            assertEquals("N/A", empty.getJSONObject(key).getString("value"), key);
        });

        // a failure fixed by the next build, which brings a commit, gives each metric a figure
        long hour = 3_600_000L;
        long now = System.currentTimeMillis();
        MetricsStore store = MetricsStore.getInstance();
        store.insertBuild("app", 1, now - 3 * hour, 60_000L, "FAILURE", "SCM", "main");
        long fixed = store.insertBuild("app", 2, now - 2 * hour, 60_000L, "SUCCESS", "SCM", "main");
        store.insertCommit(fixed, "c1", now - 4 * hour);
        JSONObject rated = overview();
        names.forEach((key, name) -> {
            assertEquals(name, rated.getJSONObject(key).getString("name"), key);
            assertNotEquals("N/A", rated.getJSONObject(key).getString("value"), key);
        });
    }

    @Test
    void eachRankingRowHasItsNumberInRawValue() throws Exception {
        MetricsStore.setInstance(null);
        j.createFreeStyleProject("app");
        MetricsStore store = MetricsStore.getInstance();
        long day = 86_400_000L;
        long now = System.currentTimeMillis();

        store.insertBuild("app", 1, now - 40 * day, 100_000L, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 2, now - 3 * day, 80_500L, "SUCCESS", "SCM", "main");
        long third = store.insertBuild("app", 3, now - 2 * day, 80_500L, "SUCCESS", "SCM", "main");
        long fourth = store.insertBuild("app", 4, now - 1 * day, 80_500L, "FAILURE", "SCM", "main");

        store.insertStage(third, "deploy", 10_000L, "SUCCESS");
        store.insertStage(fourth, "deploy", 60_000L, "FAILURE");

        JSONObject pipelines = api("dora-api/pipelines?days=30");
        assertEquals(-19.5, pipelines.getJSONArray("most_improved").getJSONObject(0).getDouble("raw_value"), 0.01);
        assertEquals(80_500, pipelines.getJSONArray("slowest").getJSONObject(0).getDouble("raw_value"), 0.01);
        assertEquals(33.33, pipelines.getJSONArray("most_failing").getJSONObject(0).getDouble("raw_value"), 0.01);
        assertEquals(50, pipelines.getJSONArray("flakiest").getJSONObject(0).getDouble("raw_value"), 0.01);

        JSONObject stages = api("dora-api/stages?days=30");
        assertEquals(35_000, stages.getJSONArray("slowest").getJSONObject(0).getDouble("raw_value"), 0.01);
        assertEquals(50, stages.getJSONArray("most_failing").getJSONObject(0).getDouble("raw_value"), 0.01);
    }

    private JSONObject overview() throws Exception {
        return JSONObject.fromObject(j.createWebClient().goTo("dora-api/overview?days=7", "application/json")
                .getWebResponse().getContentAsString());
    }

    private JSONObject api(String path) throws Exception {
        return JSONObject.fromObject(j.createWebClient().goTo(path, "application/json")
                .getWebResponse().getContentAsString());
    }

    @Test
    void extensionRegistered() {
        DoraApiAction action = Jenkins.get().getExtensionList(RootAction.class)
                .get(DoraApiAction.class);
        assertNotNull(action, "DoraApiAction should be registered");
        assertEquals("dora-api", action.getUrlName());
        assertNull(action.getIconFileName(), "API action should have no icon");
    }
}
