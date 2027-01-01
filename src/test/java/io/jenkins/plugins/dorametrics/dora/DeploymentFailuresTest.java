package io.jenkins.plugins.dorametrics.dora;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.JobScope;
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
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * With Count Deployments From a Production Stage checked, Change Fail Rate and Failed Deployment Recovery Time read
 * production deployments too. A build that deployed nothing neither fails a deployment nor starts or
 * ends a recovery, and a deployment failed when its matching stage failed, whatever the build's result.
 */
@WithJenkins
class DeploymentFailuresTest {

    private static final long MIN = 60_000L;
    private static final long HOUR = 60 * MIN;
    private static final long DAY = 24 * HOUR;
    private static final String DEFAULT_PATTERN = "(?i).*deploy.*prod.*";
    private static final String[] CI_FAILS = {"Build=FAILURE"};
    private static final String[] CI_PASSES = {"Build=SUCCESS"};
    private static final String[] DEPLOY_FAILS = {"Build=SUCCESS", "Deploy to production=FAILURE"};
    private static final String[] DEPLOY_PASSES = {"Build=SUCCESS", "Deploy to production=SUCCESS"};

    private MetricsStore store;
    private JenkinsRule j;
    private long now;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        now = System.currentTimeMillis();
    }

    private static void settings(Object... pairs) throws Exception {
        JSONObject json = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            json.put((String) pairs[i], pairs[i + 1]);
        }
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, json);
    }

    /** Checks the box, and waits for every stage name to be checked against the pattern. */
    private void stageMode() throws Exception {
        settings("deploymentsFromProductionStage", true, "productionStagePattern", DEFAULT_PATTERN);
        ProbeBuilds.classifyNow(store);
    }

    private static void everyBuild() throws Exception {
        settings("deploymentsFromProductionStage", false);
    }

    /** One build of ten minutes, without commits. */
    private void build(String job, int number, long at, String result, String... stages) {
        ProbeBuilds.build(store, job, number, at, 10 * MIN, result, null, List.of(), stages);
    }

    private JSONObject api(String path) throws Exception {
        return JSONObject.fromObject(j.createWebClient().goTo(path, "application/json").getWebResponse().getContentAsString());
    }

    private DoraCalculator forJob(String job) {
        return new DoraCalculator(store, DoraGlobalConfiguration.get(), Set.of()).forJob(job);
    }

    /** A job's recovery time over the last day, as its tab works it out, in milliseconds or N/A. */
    private String recovery(String job) {
        DoraCalculator.DoraMetric m = forJob(job).medianTimeToRestore(now - DAY, now, "^" + Pattern.quote(job) + "$");
        return m.band == DoraCalculator.DoraBand.NONE ? m.displayValue : String.valueOf((long) m.rawValue);
    }

    /** A job's fail rate over the last day, as its tab works it out. */
    private String failRate(String job) {
        return forJob(job).changeFailureRate(now - DAY, now, "^" + Pattern.quote(job) + "$").displayValue;
    }

    @Test
    void aFailedDeploymentThenACiBuildThatFailsAtBuildThenAGreenDeployment() throws Exception {
        build("app", 1, now - 4 * HOUR, "FAILURE", DEPLOY_FAILS);
        build("app", 2, now - 3 * HOUR, "FAILURE", CI_FAILS);
        build("app", 3, now - 2 * HOUR, "SUCCESS", DEPLOY_PASSES);

        stageMode();
        JSONObject overview = api("dora-api/overview?days=1");
        assertEquals("50.0%", overview.getJSONObject("change_failure_rate").getString("value"),
                "one failed deployment of two, since the CI build deployed nothing");
        assertEquals(2 * HOUR + 10 * MIN, overview.getJSONObject("mttr").getDouble("raw_value"), 0.0,
                "from the start of the failed deployment to the end of the green one");
        assertEquals(String.valueOf(2 * HOUR + 10 * MIN), recovery("app"));

        everyBuild();
        overview = api("dora-api/overview?days=1");
        assertEquals("66.7%", overview.getJSONObject("change_failure_rate").getString("value"), "two failed builds of three");
        assertEquals(2 * HOUR + 10 * MIN, overview.getJSONObject("mttr").getDouble("raw_value"), 0.0);
    }

    @Test
    void aCiBuildNeitherStartsNorEndsARecovery() throws Exception {
        build("app", 1, now - 8 * HOUR, "FAILURE", CI_FAILS);
        build("app", 2, now - 5 * HOUR, "FAILURE", DEPLOY_FAILS);
        build("app", 3, now - 4 * HOUR, "SUCCESS", CI_PASSES);
        build("app", 4, now - 2 * HOUR, "SUCCESS", DEPLOY_PASSES);

        stageMode();
        assertEquals(String.valueOf(3 * HOUR + 10 * MIN), recovery("app"),
                "from the failed deployment to the green one, past the CI builds either side");

        everyBuild();
        assertEquals(String.valueOf(4 * HOUR + 10 * MIN), recovery("app"), "from the first failed build to the next green one");
    }

    @Test
    void aFailureOpenBeforeThePeriodIsAFailedDeploymentNoDeploymentHasFixedYet() throws Exception {
        // a green CI build before the period does not fix the failed deployment
        build("late", 1, now - 3 * DAY, "FAILURE", DEPLOY_FAILS);
        build("late", 2, now - 2 * DAY, "SUCCESS", CI_PASSES);
        build("late", 3, now - 2 * HOUR, "SUCCESS", DEPLOY_PASSES);
        // a CI build that failed before the period failed no deployment
        build("ci-first", 1, now - 2 * DAY, "FAILURE", CI_FAILS);
        build("ci-first", 2, now - HOUR, "SUCCESS", DEPLOY_PASSES);
        // catchError kept the build green, but its deployment failed
        build("caught", 1, now - 2 * DAY, "SUCCESS", DEPLOY_FAILS);
        build("caught", 2, now - HOUR, "SUCCESS", DEPLOY_PASSES);

        stageMode();
        assertEquals(String.valueOf(3 * DAY - 2 * HOUR + 10 * MIN), recovery("late"));
        assertEquals("N/A", recovery("ci-first"));
        assertEquals(String.valueOf(2 * DAY - HOUR + 10 * MIN), recovery("caught"));
        assertEquals((3 * DAY - 2 * HOUR + 10 * MIN + 2 * DAY - HOUR + 10 * MIN) / 2.0,
                api("dora-api/overview?days=1").getJSONObject("mttr").getDouble("raw_value"), 0.0,
                "the median of the two recoveries over every job");

        everyBuild();
        assertEquals("N/A", recovery("late"), "the green CI build fixed it before the period");
        assertEquals(String.valueOf(2 * DAY - HOUR + 10 * MIN), recovery("ci-first"));
        assertEquals("N/A", recovery("caught"));
    }

    @Test
    void aGreenBuildWhoseDeployStageFailedIsAFailedDeploymentForTheFailRateAndRecovery() throws Exception {
        build("caught", 1, now - 3 * HOUR, "SUCCESS", DEPLOY_FAILS);
        build("caught", 2, now - HOUR, "SUCCESS", DEPLOY_PASSES);

        stageMode();
        assertEquals("50.0%", failRate("caught"));
        assertEquals(String.valueOf(2 * HOUR + 10 * MIN), recovery("caught"));

        everyBuild();
        assertEquals("0.0%", failRate("caught"));
        assertEquals("N/A", recovery("caught"));
    }

    @Test
    void anAbortedBuildCountsByItsDeployStagesForTheFailRateAndRecovery() throws Exception {
        // aborted after its deploy stage failed, after it passed, and before it ran to the end
        build("aborts", 1, now - 5 * HOUR, "ABORTED", DEPLOY_FAILS);
        build("aborts", 2, now - 3 * HOUR, "ABORTED", DEPLOY_PASSES);
        build("aborts", 3, now - 2 * HOUR, "ABORTED", "Build=SUCCESS", "Deploy to production=ABORTED");
        // a failed deployment from before the period, ended by a build aborted after its deploy stage passed
        build("late", 1, now - 2 * DAY, "FAILURE", DEPLOY_FAILS);
        build("late", 2, now - HOUR, "ABORTED", DEPLOY_PASSES);

        stageMode();
        assertEquals("50.0%", failRate("aborts"), "one failed deployment of two, and the third deployed nothing");
        assertEquals(String.valueOf(2 * HOUR + 10 * MIN), recovery("aborts"),
                "from the start of the failed deployment to the end of the aborted build that deployed");
        assertEquals(String.valueOf(2 * DAY - HOUR + 10 * MIN), recovery("late"));

        everyBuild();
        assertEquals("N/A", failRate("aborts"), "counting every build, an aborted build is left out");
        assertEquals("N/A", recovery("aborts"));
        assertEquals("N/A", recovery("late"));
    }

    @Test
    void theFailRateIsFailedDeploymentsOverDeployments() throws Exception {
        ProbeBuilds.record(store, now - HOUR);

        stageMode();
        JSONObject cfr = api("dora-api/overview?days=1").getJSONObject("change_failure_rate");
        assertEquals("44.4%", cfr.getString("value"), "app-deploy-fails twice and app-smoke-fails twice, of nine deployments");
        assertEquals(400.0 / 9, cfr.getDouble("raw_value"), 1e-9);
        assertEquals("Low", cfr.getString("band"));
        assertEquals("100.0%", failRate("app-smoke-fails"), "it deployed, then its smoke test failed");
        assertEquals("100.0%", failRate("app-deploy-fails"));
        assertEquals("0.0%", failRate("app-deploy"));
        assertEquals("N/A", failRate("app-pr-skip"), "it deployed nothing");

        everyBuild();
        assertEquals("36.4%", api("dora-api/overview?days=1").getJSONObject("change_failure_rate").getString("value"));
        assertEquals("0.0%", failRate("app-pr-skip"));
    }

    @Test
    void trendsGiveEachDayTheFailRateAndRecoveryOfItsDeployments() throws Exception {
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(2);
        long noon = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        build("app", 1, noon - 8 * HOUR, "FAILURE", CI_FAILS);
        build("app", 2, noon - 5 * HOUR, "FAILURE", DEPLOY_FAILS);
        build("app", 3, noon - 4 * HOUR, "SUCCESS", CI_PASSES);
        build("app", 4, noon - 2 * HOUR, "SUCCESS", DEPLOY_PASSES);
        build("app", 5, noon - HOUR, "FAILURE", CI_FAILS);
        stageMode();

        for (String path : new String[] {"dora-api/trends?days=7&tz=UTC", "dora-api/trends?days=7&tz=UTC&job=app"}) {
            JSONObject point = null;
            JSONArray trends = api(path).getJSONArray("trends");
            for (int i = 0; i < trends.size(); i++) {
                if (day.toString().equals(trends.getJSONObject(i).getString("date"))) {
                    point = trends.getJSONObject(i);
                }
            }
            assertNotNull(point, path);
            assertEquals(50.0, point.getDouble("change_failure_rate"), 1e-9, path + " one failed deployment of two");
            assertEquals(3 * HOUR + 10 * MIN, point.getLong("restore_time_ms"), path);
            assertEquals(5, point.getInt("total_builds"), path + " the builds stay builds");
            assertEquals(3, point.getInt("failed"), path);
        }
    }

    @Test
    void theFailuresStillOpenKeepTheScopeTheJobAndTheBranch() {
        for (String job : new String[] {"late", "other"}) {
            build(job, 1, now - 3 * DAY, "FAILURE", DEPLOY_FAILS);
            build(job, 2, now - 2 * HOUR, "SUCCESS", DEPLOY_PASSES);
        }
        // nothing deployed in the period to end its failure, a green CI build ends none
        build("still", 1, now - 3 * DAY, "FAILURE", DEPLOY_FAILS);
        build("still", 2, now - 2 * HOUR, "SUCCESS", CI_PASSES);
        // its failed deployment was on a branch that does not count
        ProbeBuilds.build(store, "branched", 1, now - 3 * DAY, 10 * MIN, "FAILURE", "feature", List.of(), DEPLOY_FAILS);
        ProbeBuilds.build(store, "branched", 2, now - 2 * HOUR, 10 * MIN, "SUCCESS", "main", List.of(), DEPLOY_PASSES);
        ProbeBuilds.classifyNow(store, DEFAULT_PATTERN);
        JobScope all = JobScope.excluding(Set.of());
        long open = now - 3 * DAY;

        Map<String, List<String>> allJobs = Map.of(
                "late", List.of("1:FAILURE@" + open),
                "other", List.of("1:FAILURE@" + open),
                "branched", List.of("1:FAILURE@" + open));
        assertEquals(allJobs, before(null, all, null));
        assertEquals(Map.of("late", List.of("1:FAILURE@" + open)), before(null, JobScope.only(Set.of("late")), null),
                "only the jobs in scope");
        assertEquals(Map.of("other", List.of("1:FAILURE@" + open)), before("other", all, null),
                "only the job named");
        assertEquals(Map.of("late", List.of("1:FAILURE@" + open), "other", List.of("1:FAILURE@" + open)),
                before(null, all, "main"), "only the branches that count");
    }

    /** The tracked builds before the period the store reads, by job, as number:result@start. */
    private Map<String, List<String>> before(String jobName, JobScope scope, String branchPattern) {
        Map<String, List<String>> before = new java.util.TreeMap<>();
        store.failureStreaksOpenAt(jobName, now - DAY, now, ".*", scope, branchPattern, DEFAULT_PATTERN)
                .before().forEach((job, builds) -> before.put(job, builds.stream()
                        .map(b -> b.buildNumber + ":" + b.result + "@" + b.timestamp).toList()));
        return before;
    }
}
