package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The JSON the REST API builds for a metric and for a ranking, and the band the overview gives
 * after a threshold that is not a number was posted.
 */
class ApiJsonTest {

    @Test
    void metricToJsonStructure() {
        var metric = new io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric(
                "Test", "42", io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand.ELITE, 42.0);
        JSONObject json = DoraApiAction.metricToJson(metric);
        assertEquals("Test", json.getString("name"));
        assertEquals("42", json.getString("value"));
        assertEquals("Elite", json.getString("band"));
        assertEquals("#116329", json.getString("color"));
        assertEquals(42.0, json.getDouble("raw_value"), 0.01);
    }

    @Test
    @WithJenkins
    void theOverviewRatesByTheDefaultAfterAChangeFailureRateThresholdOfNaNWasPosted(JenkinsRule j) throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        for (int i = 1; i <= 16; i++) {
            store.insertBuild("app", i, now - (i + 1) * 3_600_000L, 60_000, i <= 2 ? "FAILURE" : "SUCCESS", "SCM", "main");
        }
        JSONObject posted = new JSONObject();
        posted.put("cfrMediumPercent", "NaN");
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, posted);

        JSONObject cfr = JSONObject.fromObject(j.createWebClient().goTo("dora-api/overview?days=7", "application/json")
                .getWebResponse().getContentAsString()).getJSONObject("change_failure_rate");
        assertEquals("12.5%", cfr.getString("value"));
        assertEquals("Medium", cfr.getString("band"), "Medium is 15% or less by default");
    }

    @Test
    void rankingsToJsonEmpty() {
        var arr = DoraApiAction.rankingsToJson(java.util.Collections.emptyList());
        assertEquals(0, arr.size());
    }

    @Test
    void rankingsToJsonWithData() {
        var list = java.util.List.of(
                new io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline("job-a", 10.0, "10s", 5));
        var arr = DoraApiAction.rankingsToJson(list);
        assertEquals(1, arr.size());
        assertEquals("job-a", arr.getJSONObject(0).getString("job"));
    }
}
