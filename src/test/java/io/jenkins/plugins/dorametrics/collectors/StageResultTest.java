package io.jenkins.plugins.dorametrics.collectors;

import hudson.model.Result;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.store.MetricsStore.StageRecord;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A stage takes the result Jenkins gives it. An interruption keeps its own result, and
 * catchError and unstable mark the stage they run in.
 */
@WithJenkins
class StageResultTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
    }

    private Map<String, String> resultsOf(String script, Result expected) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p" + System.nanoTime());
        job.setDefinition(new CpsFlowDefinition(script, true));
        j.buildAndAssertStatus(expected, job);
        return resultsOf(job);
    }

    private static Map<String, String> resultsOf(WorkflowJob job) {
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        List<BuildRecord> builds = store.getBuilds(job.getFullName(), now - 600_000, now + 1000);
        assertEquals(1, builds.size());
        Map<String, String> results = new TreeMap<>();
        for (StageRecord stage : store.getStages(builds.get(0).id)) {
            assertNull(results.put(stage.stageName, stage.result), stage.stageName + " is recorded once");
        }
        return results;
    }

    @Test
    void aStageStoppedByATimeoutIsAborted() throws Exception {
        assertEquals(Map.of("Fetch", "SUCCESS", "Wait", "ABORTED"), resultsOf(
                """
                        stage('Fetch') { echo 'f' }
                        stage('Wait') { timeout(time: 1, unit: 'SECONDS') { sleep 60 } }""", Result.ABORTED));
    }

    @Test
    void theStageRunningWhenTheBuildIsStoppedIsAborted() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "stopped");
        job.setDefinition(new CpsFlowDefinition("stage('Before') { echo 'b' }\nstage('Long') { sleep 300 }", true));
        WorkflowRun run = job.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Sleeping for", run);
        run.doStop();
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(run));
        assertEquals(Map.of("Before", "SUCCESS", "Long", "ABORTED"), resultsOf(job));
    }

    @Test
    void catchErrorAndUnstableMarkTheStageTheyRunIn() throws Exception {
        assertEquals(Map.of("Lint", "FAILURE", "Test", "UNSTABLE", "Publish", "SUCCESS"), resultsOf(
                """
                        stage('Lint') { catchError(buildResult: 'SUCCESS', stageResult: 'FAILURE') { error 'lint failed' } }
                        stage('Test') { unstable 'flaky' }
                        stage('Publish') { echo 'p' }""", Result.UNSTABLE));
    }

    @Test
    void aWarningMarksEveryBlockAroundItAndAnErrorStillWins() throws Exception {
        assertEquals(Map.of("Release", "UNSTABLE", "Notes", "UNSTABLE",
                        "Branch: a", "UNSTABLE", "Branch: b", "SUCCESS", "Ship", "FAILURE"), resultsOf(
                """
                        stage('Release') { stage('Notes') { unstable 'notes' } }
                        parallel(a: { unstable 'a' }, b: { echo 'b' })
                        stage('Ship') { unstable 'first'; error 'then broke' }""", Result.FAILURE));
    }
}
