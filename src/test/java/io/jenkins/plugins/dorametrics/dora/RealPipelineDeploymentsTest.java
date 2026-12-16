package io.jenkins.plugins.dorametrics.dora;

import hudson.model.Result;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.JobScope;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Real pipelines on Jenkins, what the recorder stores for them, and the deployments stage mode
 * then counts: a deploy stage retried inside one build, two deploy stages of which one failed, and
 * a build that failed before its first stage, and one deploy stage name run in each cell of a matrix.
 */
@WithJenkins
class RealPipelineDeploymentsTest {

    private static final String PATTERN = "(?i).*deploy.*prod.*";
    private static final long HOUR = 3_600_000L;

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        JSONObject json = new JSONObject();
        json.put("deploymentsFromProductionStage", true);
        json.put("productionStagePattern", PATTERN);
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, json);
    }

    /** Each build of {@code job} as the recorder stored it, with its stages. */
    private static String stored(String job) {
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        List<String> rows = new ArrayList<>();
        for (MetricsStore.BuildRecord b : store.getBuilds(job, now - HOUR, now + 1000)) {
            List<String> stages = new ArrayList<>();
            for (MetricsStore.StageRecord stage : store.getStages(b.id)) {
                stages.add(stage.stageName + "=" + stage.result);
            }
            rows.add("#" + b.buildNumber + " " + b.result + " " + stages);
        }
        return String.join(", ", rows);
    }

    /** The deployments of the last hour, each as #number=result, once every stage name is checked. */
    private static String deployments(String job) {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        long now = System.currentTimeMillis();
        List<String> found = new ArrayList<>();
        for (MetricsStore.BuildRecord b : MetricsStore.getInstance().stageDeployments(job, now - HOUR, now + 1000,
                JobScope.excluding(Set.of()), PATTERN)) {
            found.add("#" + b.buildNumber + "=" + b.result);
        }
        return String.join(" ", found);
    }

    private String frequency() throws Exception {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        JSONObject overview = JSONObject.fromObject(j.createWebClient().goTo("dora-api/overview?days=1", "application/json")
                .getWebResponse().getContentAsString());
        return overview.getString("deployments_from") + " " + overview.getJSONObject("deployment_frequency").getString("value");
    }

    /** Change Fail Rate and Failed Deployment Recovery Time of the last day, which follow deployments too. */
    private String failures() throws Exception {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        JSONObject overview = JSONObject.fromObject(j.createWebClient().goTo("dora-api/overview?days=1", "application/json")
                .getWebResponse().getContentAsString());
        return overview.getJSONObject("change_failure_rate").getString("value") + " " + overview.getJSONObject("mttr").getString("value");
    }

    @Test
    void aScriptedRetryAroundTheDeployStageThatPassesIsOneSuccessfulDeployment() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "app");
        job.setDefinition(new CpsFlowDefinition("""
                stage('Build') { echo 'b' }
                def attempt = 0
                retry(2) {
                  stage('Deploy to production') {
                    attempt++
                    if (attempt == 1) { error 'registry timed out' }
                    echo 'deployed'
                  }
                }""", true));
        j.buildAndAssertStatus(Result.SUCCESS, job);
        String rows = stored("app");
        assertEquals("#1 SUCCESS [Deploy to production=SUCCESS, Deploy to production=FAILURE, Build=SUCCESS]", rows);
        assertEquals("#1=SUCCESS", deployments("app"), "the retried deploy passed and the build is green: " + rows);
        assertEquals("production_stage 1.0/day", frequency());
        assertEquals("0.0% N/A", failures(), "no failed deployment, so nothing to recover from");
    }

    @Test
    void aGreenBuildWithOneDeployStageThatFailedIsAFailedDeployment() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "regions");
        job.setDefinition(new CpsFlowDefinition("""
                stage('Deploy to production-eu') { echo 'eu' }
                stage('Deploy to production-us') {
                  catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') { error 'us is down' }
                }""", true));
        j.buildAndAssertStatus(Result.SUCCESS, job);
        String rows = stored("regions");
        assertEquals("#1 SUCCESS [Deploy to production-us=FAILURE, Deploy to production-eu=SUCCESS]", rows);
        assertEquals("#1=FAILURE", deployments("regions"), "one region never deployed, though the build is green: " + rows);
        assertEquals("production_stage 0.0/day", frequency());
        assertEquals("100.0% N/A", failures(), "its one deployment failed and nothing deployed after it");
    }

    @Test
    void aPipelineBuildThatFailedBeforeItsFirstStageDeployedNothing() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "app-deploy-prod");
        String deploys = "stage('Build') { echo 'b' }\nstage('Deploy to production') { echo 'd' }";
        job.setDefinition(new CpsFlowDefinition(deploys, true));
        j.buildAndAssertStatus(Result.SUCCESS, job);
        // fails before any stage, as a library that cannot load or a checkout outside a stage does
        job.setDefinition(new CpsFlowDefinition("error 'could not load the shared library'\n" + deploys, true));
        j.buildAndAssertStatus(Result.FAILURE, job);
        job.setDefinition(new CpsFlowDefinition(deploys, true));
        j.buildAndAssertStatus(Result.SUCCESS, job);
        String rows = stored("app-deploy-prod");
        assertEquals("#1 SUCCESS [Deploy to production=SUCCESS, Build=SUCCESS], #2 FAILURE [], "
                + "#3 SUCCESS [Deploy to production=SUCCESS, Build=SUCCESS]", rows);
        assertEquals("#1=SUCCESS #3=SUCCESS", deployments("app-deploy-prod"), "build 2 ran no stage: " + rows);
        assertEquals("production_stage 2.0/day", frequency());
        assertEquals("0.0% N/A", failures(), "build 2 deployed nothing, so it neither failed a deployment nor opened a recovery");
    }

    @Test
    void deployStagesWithOneNameInAMatrixCountAsAttemptsOfOneStage() throws Exception {
        // a matrix over REGION as Declarative runs it, one parallel cell for each value, each with the same inner stage
        String matrix = """
                def cells = [:]
                for (r in ['eu', 'us']) {
                  def region = r
                  def name = "Matrix - REGION = '${region}'".toString()
                  cells[name] = { stage(name) {
                    stage('Deploy to production') {
                      if (region == 'eu') { catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') { error 'eu is down' } }
                      else { echo 'us deployed' }
                    }
                  } }
                }
                stage('Regions') { parallel cells }""";
        WorkflowJob same = j.createProject(WorkflowJob.class, "matrix");
        same.setDefinition(new CpsFlowDefinition(matrix, true));
        j.buildAndAssertStatus(Result.SUCCESS, same);
        WorkflowJob named = j.createProject(WorkflowJob.class, "matrix-named");
        named.setDefinition(new CpsFlowDefinition(matrix.replace("stage('Deploy to production')",
                "stage(\"Deploy to production ${region}\".toString())"), true));
        j.buildAndAssertStatus(Result.SUCCESS, named);
        assertEquals("#1=SUCCESS", deployments("matrix"),
                "the cells share one stage name, so they are attempts of one stage and one passed: " + stored("matrix"));
        assertEquals("#1=FAILURE", deployments("matrix-named"),
                "with the region in the stage name, eu never passed: " + stored("matrix-named"));
    }
}
