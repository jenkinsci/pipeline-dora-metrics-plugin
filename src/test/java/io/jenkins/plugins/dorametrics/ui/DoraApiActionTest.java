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

    @Test
    void extensionRegistered() {
        DoraApiAction action = Jenkins.get().getExtensionList(RootAction.class)
                .get(DoraApiAction.class);
        assertNotNull(action, "DoraApiAction should be registered");
        assertEquals("dora-api", action.getUrlName());
        assertNull(action.getIconFileName(), "API action should have no icon");
    }
}
