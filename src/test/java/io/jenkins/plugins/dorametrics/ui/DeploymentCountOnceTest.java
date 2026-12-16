package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import io.jenkins.plugins.dorametrics.util.Period;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In stage mode Deployment Frequency and Change Fail Rate both come from one count of the
 * production deployments, so the overview, the dashboard and the job tab read it once a request.
 */
@WithJenkins
class DeploymentCountOnceTest {

    private static final long HOUR = 3_600_000L;

    private JenkinsRule j;
    private MetricsStore store;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        for (String job : new String[] {"app-deploy", "app-deploy-fails", "app-smoke-fails", "app-pr-skip", "app-scripted"}) {
            j.createFreeStyleProject(job);
        }
        ProbeBuilds.record(store, System.currentTimeMillis() - 3 * HOUR);
        JSONObject json = new JSONObject();
        json.put("deploymentsFromProductionStage", true);
        json.put("productionStagePattern", "(?i).*deploy.*prod.*");
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, json);
        ProbeBuilds.classifyNow(store);
    }

    private HtmlPage page(String url) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        return wc.goTo(url);
    }

    @Test
    void theOverviewCountsTheDeploymentsOnce() {
        long before = ProbeBuilds.stageCountsRead(store);
        JSONObject json = DoraApiAction.overviewJson(DoraApiAction.parsePeriod("30", null, null, "UTC", DoraApiAction.DEFAULT_DAYS));
        assertEquals("44.4%", json.getJSONObject("change_failure_rate").getString("value"), json.toString());
        assertEquals(1, ProbeBuilds.stageCountsRead(store) - before, "frequency and fail rate share one count");
    }

    @Test
    void theDashboardAndTheJobTabCountTheDeploymentsOnceAPage() throws Exception {
        long before = ProbeBuilds.stageCountsRead(store);
        page("dora-metrics/");
        assertEquals(1, ProbeBuilds.stageCountsRead(store) - before, "the dashboard's cards");
        before = ProbeBuilds.stageCountsRead(store);
        page("job/app-deploy/dora-metrics/");
        assertEquals(1, ProbeBuilds.stageCountsRead(store) - before, "the job tab's cards");
    }
}
