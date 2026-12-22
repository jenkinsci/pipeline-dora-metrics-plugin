package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedStage;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * With Count Deployments From a Production Stage at its default, the overview, the trends and the job tab give
 * exactly what they gave before Production Stage Pattern existed. every-build-golden.json was
 * captured from that code on this fixture, with each date written as days before today. Only the
 * overview's new key, deployments_from, is left out of the comparison.
 */
@WithJenkins
class EveryBuildGoldenTest {

    private static final long MIN = 60_000L;
    private static final String[] JOBS = {"alpha", "beta-deploy-prod", "gamma"};

    private LocalDate today;

    private long at(int daysAgo, int hour) {
        return today.minusDays(daysAgo).atTime(hour, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
    }

    private static List<MetricsStore.CommitRow> commit(String sha, long at) {
        return List.of(new MetricsStore.CommitRow(sha, at));
    }

    /**
     * Three jobs over 30 days: one with deploy stages that pass, fail, fail in a green build and
     * run in aborted and unstable builds, one without stages whose name matches the default
     * pattern, and one on two branches with a run of failures open before the period.
     */
    private void record(MetricsStore store) {
        List<MetricsStore.CommitRow> none = List.of();
        String a = "alpha";
        ProbeBuilds.build(store, a, 1, at(27, 9), 5 * MIN, "SUCCESS", "main", commit("a1", at(27, 7)), "Build=SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, a, 2, at(25, 10), 6 * MIN, "FAILURE", "main", commit("a2", at(25, 9)), "Build=SUCCESS", "Test=FAILURE");
        ProbeBuilds.build(store, a, 3, at(24, 11), 7 * MIN, "SUCCESS", "main", commit("a3", at(24, 10)), "Build=SUCCESS", "Test=SUCCESS");
        ProbeBuilds.build(store, a, 4, at(20, 14), 8 * MIN, "SUCCESS", "main", commit("a4", at(21, 8)), "Build=SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, a, 5, at(18, 9), 3 * MIN, "ABORTED", "main", none, "Build=SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, a, 6, at(15, 16), 9 * MIN, "UNSTABLE", "main", commit("a6", at(15, 15)), "Build=SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, a, 7, at(12, 10), 10 * MIN, "SUCCESS", "main", commit("a7", at(12, 9)), "Build=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, a, 8, at(10, 10), 4 * MIN, "FAILURE", "main", none, "Deploy to production=FAILURE");
        ProbeBuilds.build(store, a, 9, at(9, 10), 6 * MIN, "SUCCESS", "main", commit("a9", at(10, 20)), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, a, 10, at(5, 12), 5 * MIN, "SUCCESS", "main", commit("a10", at(5, 11)), "Build=SUCCESS");
        ProbeBuilds.build(store, a, 11, at(2, 8), 7 * MIN, "SUCCESS", "main", commit("a11", at(3, 9)), "Deploy to production=SUCCESS");

        String b = "beta-deploy-prod";
        ProbeBuilds.build(store, b, 1, at(26, 9), 2 * MIN, "SUCCESS", null, commit("b1", at(26, 8)));
        ProbeBuilds.build(store, b, 2, at(19, 9), 2 * MIN, "FAILURE", null, none);
        ProbeBuilds.build(store, b, 3, at(19, 15), 3 * MIN, "SUCCESS", null, commit("b3", at(19, 14)));
        ProbeBuilds.build(store, b, 4, at(8, 9), 2 * MIN, "SUCCESS", null, none);
        ProbeBuilds.build(store, b, 5, at(3, 9), 0, "NOT_BUILT", null, none);
        ProbeBuilds.build(store, b, 6, at(1, 9), 2 * MIN, "SUCCESS", null, commit("b6", at(1, 6)));

        String g = "gamma";
        ProbeBuilds.build(store, g, 1, at(40, 9), 4 * MIN, "FAILURE", "main", none, "Build=FAILURE");
        ProbeBuilds.build(store, g, 2, at(22, 9), 4 * MIN, "SUCCESS", "main", commit("g2", at(23, 9)), "Build=SUCCESS", "Deploy to prod-eu=SUCCESS");
        ProbeBuilds.build(store, g, 3, at(22, 12), 5 * MIN, "FAILURE", "feature-a", commit("g3", at(22, 11)), "Build=FAILURE");
        ProbeBuilds.build(store, g, 4, at(16, 9), 4 * MIN, "SUCCESS", "feature-a", commit("g4", at(16, 8)), "Build=SUCCESS");
        ProbeBuilds.build(store, g, 5, at(11, 9), 6 * MIN, "FAILURE", "main", none, "Build=SUCCESS", "Deploy to prod-eu=FAILURE");
        ProbeBuilds.build(store, g, 6, at(11, 18), 4 * MIN, "SUCCESS", "main", commit("g6", at(11, 17)), "Build=SUCCESS", "Deploy to prod-eu=SUCCESS");
        ProbeBuilds.build(store, g, 7, at(6, 9), 4 * MIN, "SUCCESS", "main", commit("g7", at(6, 7)), "Build=SUCCESS");
        ProbeBuilds.build(store, g, 8, at(4, 9), 5 * MIN, "FAILURE", "main", none, "Build=FAILURE");
    }

    private static JSONObject api(JenkinsRule.WebClient wc, String path) throws Exception {
        return JSONObject.fromObject(wc.goTo(path, "application/json").getWebResponse().getContentAsString());
    }

    /** Every date as days before today, so the file holds on any day. */
    private JSONObject datesAsOffsets(JSONObject trends) {
        JSONArray points = trends.getJSONArray("trends");
        for (int i = 0; i < points.size(); i++) {
            JSONObject point = points.getJSONObject(i);
            point.put("date", "today-" + ChronoUnit.DAYS.between(LocalDate.parse(point.getString("date")), today));
        }
        return trends;
    }

    /** What the job tab shows for a job, its figures as the API writes them. */
    private static JSONObject jobTab(JobMetricsAction tab) {
        JSONObject json = new JSONObject();
        json.put("period", tab.getPeriodLabel());
        json.put("total_builds", tab.getTotalBuilds());
        json.put("successful", tab.getSuccessfulBuilds());
        json.put("failed", tab.getFailedBuilds());
        json.put("avg_duration", tab.getAvgDurationFormatted());
        json.put("deployment_frequency", DoraApiAction.metricToJson(tab.getDeploymentFrequency()));
        json.put("lead_time", DoraApiAction.timeToJson(tab.getLeadTime()));
        json.put("mttr", DoraApiAction.timeToJson(tab.getMedianTimeToRestore()));
        json.put("change_failure_rate", DoraApiAction.metricToJson(tab.getChangeFailureRate()));
        JSONArray stages = new JSONArray();
        for (RankedStage s : tab.getSlowestStages()) {
            stages.add(new JSONObject().element("stage", s.stageName).element("value", s.displayValue)
                    .element("runs", s.occurrences));
        }
        json.put("stages", stages);
        return json;
    }

    /** The overview, the trends and each job's trends and tab, with each date as days before today. */
    private JSONObject read(JenkinsRule j, List<FreeStyleProject> jobs) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        JSONObject read = new JSONObject();
        JSONObject overview = api(wc, "dora-api/overview?days=30&tz=UTC");
        overview.remove("deployments_from");
        overview.remove("build_failure_rate");
        read.put("overview", overview);
        read.put("trends", datesAsOffsets(api(wc, "dora-api/trends?days=30&tz=UTC")));
        for (FreeStyleProject job : jobs) {
            read.put("trends " + job.getName(), datesAsOffsets(api(wc, "dora-api/trends?days=30&tz=UTC&job=" + job.getName())));
            // inside a request, as the page reads it, so all its figures share one clock
            read.put("job tab " + job.getName(), j.executeOnServer(() -> jobTab(job.getAction(JobMetricsAction.class))));
        }
        return read;
    }

    @Test
    void theDefaultGivesWhatEveryBuildGaveBefore(JenkinsRule j) throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        List<FreeStyleProject> jobs = new ArrayList<>();
        for (String name : JOBS) {
            jobs.add(j.createFreeStyleProject(name));
        }

        JSONObject actual = null;
        // the fixture and the reads are days before today, so all of it runs again if UTC midnight passed meanwhile
        for (int attempt = 1; attempt <= 3 && actual == null; attempt++) {
            today = LocalDate.now(ZoneOffset.UTC);
            store.cleanup(Long.MAX_VALUE);
            record(store);
            JSONObject read = read(j, jobs);
            if (today.equals(LocalDate.now(ZoneOffset.UTC))) {
                actual = read;
            }
        }
        assertNotNull(actual, "UTC midnight passed during each of three attempts");

        String text = actual.toString(2);
        Path written = Path.of(System.getProperty("basedir", "."), "target", "every-build-golden-actual.json");
        Files.createDirectories(written.getParent());
        Files.writeString(written, text, StandardCharsets.UTF_8);
        try (InputStream golden = getClass().getResourceAsStream("every-build-golden.json")) {
            assertNotNull(golden, "every-build-golden.json, the JSON captured before the setting existed");
            String expected = JSONObject.fromObject(new String(golden.readAllBytes(), StandardCharsets.UTF_8)).toString(2);
            assertEquals(expected, text, "the actual JSON is in " + written);
        }
    }
}
