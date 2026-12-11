package io.jenkins.plugins.dorametrics.ui;

import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The JSON the REST API builds for a metric and for a ranking. */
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
