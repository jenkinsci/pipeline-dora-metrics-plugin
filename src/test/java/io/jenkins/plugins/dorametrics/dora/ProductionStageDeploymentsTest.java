package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * With Count Deployments From a Production Stage checked, a deployment is a build that ran a stage matching
 * Production Stage Pattern, or a build without stages whose job name matches. Deployment Frequency
 * and Change Lead Time follow deployments, and the rest of the figures stay on builds.
 */
@WithJenkins
class ProductionStageDeploymentsTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final String DEFAULT_PATTERN = "(?i).*deploy.*prod.*";

    private JenkinsRule j;
    private MetricsStore store;
    private long now;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        now = System.currentTimeMillis();
    }

    /** The settings as the form posts them, everything else at its default. */
    private static void settings(Object... pairs) throws Exception {
        JSONObject json = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            json.put((String) pairs[i], pairs[i + 1]);
        }
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, json);
    }

    private static void stageMode(String pattern) throws Exception {
        settings("deploymentsFromProductionStage", true, "productionStagePattern", pattern);
    }

    private static void everyBuild() throws Exception {
        settings("deploymentsFromProductionStage", false);
    }

    /** What {@code path} answers once every stage name is checked against the pattern in use. */
    private JSONObject api(String path) throws Exception {
        ProbeBuilds.classifyNow(store);
        return JSONObject.fromObject(j.createWebClient().goTo(path, "application/json").getWebResponse().getContentAsString());
    }

    private static String pattern(String job) {
        return "^" + Pattern.quote(job) + "$";
    }

    /** The calculator of one job's tab, once every stage name is checked against the pattern in use. */
    private DoraCalculator forJob(String job) {
        ProbeBuilds.classifyNow(store);
        return new DoraCalculator(store, DoraGlobalConfiguration.get(), Set.of()).forJob(job);
    }

    /** A job's Deployment Frequency over the last day, as its tab works it out: the value, then the band. */
    private String frequency(String job) {
        DoraCalculator.DoraMetric m = forJob(job).deploymentFrequency(now - DAY, now, pattern(job));
        return m.displayValue + " " + m.band.label;
    }

    private static MetricsStore.CommitRow commit(String sha, long at) {
        return new MetricsStore.CommitRow(sha, at);
    }

    @Test
    void everyBuildModeKeepsTheNumbersOfEveryGreenBuild() throws Exception {
        ProbeBuilds.record(store, now - HOUR);

        JSONObject overview = api("dora-api/overview?days=1");
        assertEquals("7.0/day", overview.getJSONObject("deployment_frequency").getString("value"));
        assertEquals(7.0, overview.getJSONObject("deployment_frequency").getDouble("raw_value"), 1e-9);
        assertEquals("36.4%", overview.getJSONObject("change_failure_rate").getString("value"), "4 failed of 11");
    }

    @Test
    void stageModeCountsOnlyBuildsThatRanAProductionStage() throws Exception {
        ProbeBuilds.record(store, now - HOUR);

        for (String pattern : new String[] {"Deploy to production.*", DEFAULT_PATTERN}) {
            stageMode(pattern);
            JSONObject overview = api("dora-api/overview?days=1");
            assertEquals("5.0/day", overview.getJSONObject("deployment_frequency").getString("value"),
                    "three app-deploy builds and two app-scripted builds, with " + pattern);
            assertEquals(5.0, overview.getJSONObject("deployment_frequency").getDouble("raw_value"), 1e-9, pattern);
            assertEquals("36.4%", overview.getJSONObject("change_failure_rate").getString("value"),
                    "the fail rate stays on builds until it follows deployments too, with " + pattern);
        }
    }

    @Test
    void aBuildWhoseDeployStageWasSkippedIsNotADeployment() throws Exception {
        ProbeBuilds.record(store, now - HOUR);
        stageMode(DEFAULT_PATTERN);

        assertEquals("N/A N/A", frequency("app-pr-skip"), "its deploy stage was skipped by when, so no row was stored");
        assertEquals("2.0/day Elite", frequency("app-scripted"));
    }

    @Test
    void aFailedBuildIsAFailedDeploymentOnlyWhenItRanAMatchingStage() throws Exception {
        ProbeBuilds.record(store, now - HOUR);

        stageMode(DEFAULT_PATTERN);
        assertEquals("0.0/day Low", frequency("app-deploy-fails"), "its deploy stage failed");
        assertEquals("0.0/day Low", frequency("app-smoke-fails"), "it deployed, then its smoke test failed");

        stageMode("Release.*");
        assertEquals("N/A N/A", frequency("app-deploy-fails"), "no stage matches, so nothing was deployed");
        assertEquals("N/A N/A", frequency("app-smoke-fails"));
    }

    @Test
    void severalMatchingStagesInOneBuildAreOneDeployment() throws Exception {
        ProbeBuilds.record(store, now - HOUR);
        ProbeBuilds.build(store, "app-deploy", 4, now - 10 * MIN, "SUCCESS", "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("3.0/day Elite", frequency("app-deploy"),
                "three matching stages in each of three builds, and a fourth build that ran none");
    }

    @Test
    void aBuildWithoutStagesCountsWhenItsJobNameMatches() throws Exception {
        ProbeBuilds.build(store, "team/deploy-prod", 1, now - HOUR, "SUCCESS");
        ProbeBuilds.build(store, "team/app-ci", 1, now - HOUR, "SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("1.0/day Elite", frequency("team/deploy-prod"), "a freestyle build has no stages, so its job name decides");
        assertEquals("N/A N/A", frequency("team/app-ci"));
    }

    @Test
    void aBuildWithStagesDoesNotCountByItsJobName() throws Exception {
        ProbeBuilds.build(store, "deploy-prod-pipeline", 1, now - HOUR, "SUCCESS", "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("N/A N/A", frequency("deploy-prod-pipeline"), "its stages were recorded and none matches");
    }

    @Test
    void aMatchingStageThatFailedInAGreenBuildIsAFailedDeployment() throws Exception {
        // catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') around the deploy
        ProbeBuilds.build(store, "app-catch", 1, now - HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=FAILURE");
        stageMode(DEFAULT_PATTERN);

        assertEquals("0.0/day Low", frequency("app-catch"));
    }

    @Test
    void anAbortedBuildWhoseDeployStagePassedIsASuccessfulDeployment() throws Exception {
        ProbeBuilds.build(store, "app-aborted", 1, now - 2 * HOUR, "ABORTED", "Build=SUCCESS", "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "app-aborted", 2, now - HOUR, "SUCCESS", "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("1.0/day Elite", frequency("app-aborted"), "production got the change and nothing failed");
    }

    @Test
    void aChangeAnAbortedBuildDeployedHasItsOwnLeadTime() throws Exception {
        ProbeBuilds.build(store, "app", 1, now - 9 * HOUR, 30_000, "ABORTED", "main",
                List.of(commit("c1", now - 10 * HOUR)), "Deploy to production=SUCCESS", "Wait for approval=ABORTED");
        ProbeBuilds.build(store, "app", 2, now - 2 * HOUR, 30_000, "SUCCESS", "main", List.of(), "Deploy to production=SUCCESS");
        // the only deployment of its job, aborted after its deploy stage passed
        ProbeBuilds.build(store, "solo", 1, now - 3 * HOUR, 30_000, "ABORTED", "main",
                List.of(commit("s1", now - 4 * HOUR)), "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        long expected = HOUR + 30_000;
        assertEquals(expected, api("dora-api/overview?days=30").getJSONObject("lead_time").getLong("raw_value"),
                "from the commit to the end of the build that deployed it");
        assertEquals((double) expected, forJob("app").leadTimeForChanges(now - 30 * DAY, now, pattern("app")).rawValue, 0);
        assertEquals((double) expected, forJob("solo").leadTimeForChanges(now - 30 * DAY, now, pattern("solo")).rawValue, 0,
                "a job whose only deployment was aborted after it deployed");
    }

    @Test
    void aGreenBuildWithOneRegionThatFailedIsAFailedDeployment() throws Exception {
        // catchError(buildResult: 'SUCCESS') around each region
        ProbeBuilds.build(store, "app-regions", 1, now - HOUR, "SUCCESS",
                "Deploy to production-eu=FAILURE", "Deploy to production-us=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("0.0/day Low", frequency("app-regions"));
    }

    @Test
    void anAbortedBuildWhoseDeployStageFailedIsAFailedDeployment() throws Exception {
        ProbeBuilds.build(store, "app-aborted", 1, now - 2 * HOUR, "ABORTED", "Build=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "app-aborted", 2, now - HOUR, "SUCCESS", "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("0.0/day Low", frequency("app-aborted"));
    }

    @Test
    void aDeployStageThatWasAbortedDoesNotMakeADeployment() throws Exception {
        ProbeBuilds.build(store, "app-timeout", 1, now - 2 * HOUR, "ABORTED", "Build=SUCCESS", "Deploy to production=ABORTED");
        ProbeBuilds.build(store, "app-timeout", 2, now - HOUR, "SUCCESS", "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("N/A N/A", frequency("app-timeout"));
    }

    @Test
    void aDeployStageThatDidNotRunToTheEndInAGreenBuildIsNoDeployment() throws Exception {
        ProbeBuilds.build(store, "app-cut", 1, now - HOUR, "SUCCESS", "Build=SUCCESS", "Deploy to production=NOT_BUILT");
        ProbeBuilds.build(store, "app-cut", 2, now - 30 * MIN, "SUCCESS", "Build=SUCCESS", "Deploy to production=ABORTED");
        stageMode(DEFAULT_PATTERN);

        assertEquals("N/A N/A", frequency("app-cut"));
    }

    @Test
    void rowsStoredWithTheBoxOnCountOnceItIsTurnedOff() throws Exception {
        everyBuild();
        ProbeBuilds.record(store, now - HOUR);
        assertEquals("7.0/day", api("dora-api/overview?days=1").getJSONObject("deployment_frequency").getString("value"));

        stageMode(DEFAULT_PATTERN);
        assertEquals("5.0/day", api("dora-api/overview?days=1").getJSONObject("deployment_frequency").getString("value"));

        everyBuild();
        assertEquals("7.0/day", api("dora-api/overview?days=1").getJSONObject("deployment_frequency").getString("value"));
    }

    @Test
    void theBranchAndJobSettingsStillApplyFirst() throws Exception {
        ProbeBuilds.build(store, "svc", 1, now - 5 * HOUR, 30_000, "SUCCESS", "main", List.of(), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "svc", 2, now - 4 * HOUR, 30_000, "SUCCESS", "main", List.of(), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "svc", 3, now - 3 * HOUR, 30_000, "SUCCESS", "feature-x", List.of(), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "svc", 4, now - 2 * HOUR, 30_000, "SUCCESS", "main", List.of(), "Build=SUCCESS");
        ProbeBuilds.build(store, "svc-old", 1, now - 2 * HOUR, 30_000, "SUCCESS", "main", List.of(), "Deploy to production=SUCCESS");

        settings("deploymentsFromProductionStage", true, "productionStagePattern", DEFAULT_PATTERN, "trackAllBranches", false,
                "productionBranchPattern", "main", "excludedJobPattern", "svc-old");
        assertEquals("2.0/day", api("dora-api/overview?days=1").getJSONObject("deployment_frequency").getString("value"),
                "the deploys on main of the tracked job only");
        JSONArray trends = api("dora-api/trends?days=2&tz=UTC").getJSONArray("trends");
        int deployments = 0;
        for (int i = 0; i < trends.size(); i++) {
            deployments += trends.getJSONObject(i).getInt("deployments");
        }
        assertEquals(2, deployments, "the days count the same deploys");
    }

    @Test
    void theCommitsOfBuildsThatDeployedNothingGoToTheNextDeployment() throws Exception {
        ProbeBuilds.build(store, "web", 1, now - 20 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c1", now - 30 * HOUR)), "Build=SUCCESS");
        ProbeBuilds.build(store, "web", 2, now - 15 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c2", now - 16 * HOUR)), "Build=SUCCESS");
        ProbeBuilds.build(store, "web", 3, now - 10 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c3", now - 11 * HOUR)), "Build=SUCCESS", "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        long expected = 20 * HOUR + 10 * MIN;
        JSONObject lead = api("dora-api/overview?days=30").getJSONObject("lead_time");
        assertEquals(expected, lead.getLong("raw_value"), "from the first commit of the CI builds to the end of the deploy");
        assertEquals((double) expected, forJob("web").leadTimeForChanges(now - 30 * DAY, now, pattern("web")).rawValue, 0,
                "the job tab reads the same");
    }

    @Test
    void leadTimeStartsAfterTheLastDeploymentBeforeThePeriod() throws Exception {
        ProbeBuilds.build(store, "api", 1, now - 40 * DAY, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c0", now - 41 * DAY)), "Deploy to production=SUCCESS");
        ProbeBuilds.build(store, "api", 2, now - 36 * DAY, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c1", now - 37 * DAY)), "Build=SUCCESS");
        ProbeBuilds.build(store, "api", 3, now - 35 * DAY, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c2", now - 35 * DAY - HOUR)), "Build=SUCCESS");
        ProbeBuilds.build(store, "api", 4, now - 2 * DAY, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c3", now - 3 * DAY)), "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        long expected = 35 * DAY + 10 * MIN;
        assertEquals(expected, api("dora-api/overview?days=30").getJSONObject("lead_time").getLong("raw_value"),
                "the CI builds before the period deployed nothing, so their commits wait for the deploy in the period");
        assertEquals((double) expected, forJob("api").leadTimeForChanges(now - 30 * DAY, now, pattern("api")).rawValue, 0);
    }

    @Test
    void aJobThatNeverDeployedHasNoLeadTime() throws Exception {
        ProbeBuilds.build(store, "lib", 1, now - 5 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c1", now - 6 * HOUR)), "Build=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        assertEquals("N/A", api("dora-api/overview?days=30").getJSONObject("lead_time").getString("value"));
        assertEquals("N/A", forJob("lib").leadTimeForChanges(now - 30 * DAY, now, pattern("lib")).displayValue);
    }

    @Test
    void aFailedDeploymentPassesItsCommitsOnToTheNextOne() throws Exception {
        ProbeBuilds.build(store, "pay", 1, now - 20 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c1", now - 30 * HOUR)), "Build=SUCCESS", "Deploy to production=FAILURE");
        ProbeBuilds.build(store, "pay", 2, now - 10 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c2", now - 12 * HOUR)), "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        long expected = 20 * HOUR + 10 * MIN;
        assertEquals(expected, api("dora-api/overview?days=30").getJSONObject("lead_time").getLong("raw_value"));
        assertEquals((double) expected, forJob("pay").leadTimeForChanges(now - 30 * DAY, now, pattern("pay")).rawValue, 0);
    }

    @Test
    void trendsCountTheDaysDeploymentsAndKeepTheDaysBuilds() throws Exception {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        long noon = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        ProbeBuilds.record(store, noon);
        ProbeBuilds.build(store, "web", 1, noon - 2 * HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c1", noon - 8 * HOUR)), "Build=SUCCESS");
        ProbeBuilds.build(store, "web", 2, noon - HOUR, 10 * MIN, "SUCCESS", "main",
                List.of(commit("c2", noon - 3 * HOUR)), "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);

        for (String path : new String[] {"dora-api/trends?days=7&tz=UTC", "dora-api/trends?days=7&tz=UTC&job=web"}) {
            JSONObject point = null;
            JSONArray trends = api(path).getJSONArray("trends");
            for (int i = 0; i < trends.size(); i++) {
                if (day.toString().equals(trends.getJSONObject(i).getString("date"))) {
                    point = trends.getJSONObject(i);
                }
            }
            assertNotNull(point, path);
            boolean all = !path.contains("job=");
            assertEquals(all ? 13 : 2, point.getInt("total_builds"), path + " counts every build");
            assertEquals(all ? 9 : 2, point.getInt("successful"), path);
            assertEquals(all ? 4 : 0, point.getInt("failed"), path);
            assertEquals(all ? 6 : 1, point.getInt("deployments"), path + " counts the successful deployments");
            assertEquals(7 * HOUR + 10 * MIN, point.getLong("lead_time_ms"), path + " from c1 to the end of the deploy");
        }
    }
}
