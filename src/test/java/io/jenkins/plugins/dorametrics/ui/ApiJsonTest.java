package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** Skewed times give their medians, with the means in mean_ms, in the overview and in trends. */
    @Test
    @WithJenkins
    void theOverviewAndTrendsGiveMediansWithTheMeanInMeanMs(JenkinsRule j) throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        JenkinsRule.WebClient wc = j.createWebClient();
        JSONObject empty = json(wc, "dora-api/overview?days=30&tz=UTC");
        for (String key : new String[] {"lead_time", "mttr"}) {
            assertTrue(empty.getJSONObject(key).has("mean_ms"), key + " has mean_ms");
            assertTrue(empty.getJSONObject(key).get("mean_ms") instanceof JSONNull, key + " has no mean with nothing to measure");
        }

        long minute = 60_000L;
        long hour = 60 * minute;
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        long at = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        long[] restores = {10 * minute, 20 * minute, 30 * hour};
        for (int i = 0; i < restores.length; i++) {
            store.insertBuild("r" + i, 1, at + minute - restores[i], minute, "FAILURE", "SCM", "main");
            store.insertBuild("r" + i, 2, at, minute, "SUCCESS", "SCM", "main");
        }
        long[] leads = {hour, 2 * hour, 480 * hour};
        for (int i = 0; i < leads.length; i++) {
            long id = store.insertBuild("l" + i, 1, at, minute, "SUCCESS", "SCM", "main");
            store.insertCommit(id, "c" + i, "dev@test.com", at + minute - leads[i]);
        }

        JSONObject overview = json(wc, "dora-api/overview?days=30&tz=UTC");
        JSONObject lead = overview.getJSONObject("lead_time");
        assertEquals("2.0h", lead.getString("value"));
        assertEquals("Elite", lead.getString("band"), "where the mean of 6.7d is High");
        assertEquals(2 * hour, lead.getLong("raw_value"));
        assertEquals(579_600_000L, lead.getLong("mean_ms"), "the mean is kept");
        JSONObject mttr = overview.getJSONObject("mttr");
        assertEquals("20m 0s", mttr.getString("value"));
        assertEquals("Elite", mttr.getString("band"), "where the mean of 10.2h is High");
        assertEquals(20 * minute, mttr.getLong("raw_value"));
        assertEquals(36_600_000L, mttr.getLong("mean_ms"), "the mean is kept");
        assertFalse(overview.getJSONObject("deployment_frequency").has("mean_ms"), "only the two times have a mean");
        assertFalse(overview.getJSONObject("change_failure_rate").has("mean_ms"), "only the two times have a mean");

        JSONObject point = null;
        JSONArray trends = json(wc, "dora-api/trends?days=30&tz=UTC").getJSONArray("trends");
        for (int i = 0; i < trends.size(); i++) {
            if (day.toString().equals(trends.getJSONObject(i).getString("date"))) {
                point = trends.getJSONObject(i);
            }
        }
        assertEquals(2 * hour, point.getLong("lead_time_ms"), "the day's median");
        assertEquals(20 * minute, point.getLong("restore_time_ms"), "the day's median");
    }

    /** A lead time below zero, a commit dated after its deployment ended, is left out of the median and of mean_ms. */
    @Test
    @WithJenkins
    void aNegativeLeadTimeIsLeftOutOfTheMedianAndTheMean(JenkinsRule j) throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        long minute = 60_000L;
        long hour = 60 * minute;
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        long at = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        long[] leads = {-30 * minute, hour, 2 * hour, 6 * hour};
        for (int i = 0; i < leads.length; i++) {
            long id = store.insertBuild("m" + i, 1, at, minute, "SUCCESS", "SCM", "main");
            store.insertCommit(id, "c" + i, at + minute - leads[i]);
        }

        JenkinsRule.WebClient wc = j.createWebClient();
        JSONObject lead = json(wc, "dora-api/overview?days=30&tz=UTC").getJSONObject("lead_time");
        assertEquals(2 * hour, lead.getLong("raw_value"), "the median of 1h, 2h and 6h, where all four give 1.5h");
        assertEquals("2.0h", lead.getString("value"));
        assertEquals(3 * hour, lead.getLong("mean_ms"), "the mean of 1h, 2h and 6h, where all four give 2.125h");

        JSONObject point = null;
        JSONArray trends = json(wc, "dora-api/trends?days=30&tz=UTC").getJSONArray("trends");
        for (int i = 0; i < trends.size(); i++) {
            if (day.toString().equals(trends.getJSONObject(i).getString("date"))) {
                point = trends.getJSONObject(i);
            }
        }
        assertEquals(2 * hour, point.getLong("lead_time_ms"), "the day leaves it out too");
    }

    private static JSONObject json(JenkinsRule.WebClient wc, String path) throws Exception {
        return JSONObject.fromObject(wc.goTo(path, "application/json").getWebResponse().getContentAsString());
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
        assertEquals(10.0, arr.getJSONObject(0).getDouble("raw_value"), 0.001);
    }
}
