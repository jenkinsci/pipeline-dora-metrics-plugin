package io.jenkins.plugins.dorametrics.rankings;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedStage;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.ui.DoraDashboardAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@WithJenkins
class RankingFixesTest {

    private static final long DAY = 86_400_000L;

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

    private PipelineRanker ranker() {
        return new PipelineRanker(store, Collections.emptySet());
    }

    private static List<String> names(List<RankedPipeline> ranked) {
        return ranked.stream().map(p -> p.jobName).collect(Collectors.toList());
    }

    @Test
    void mostImprovedListsOnlyPipelinesThatGotFaster() {
        store.insertBuild("faster", 1, now - 40 * DAY, 100_000, "SUCCESS", "SCM", "main");
        store.insertBuild("faster", 2, now - DAY, 50_000, "SUCCESS", "SCM", "main");
        store.insertBuild("slower", 1, now - 40 * DAY, 50_000, "SUCCESS", "SCM", "main");
        store.insertBuild("slower", 2, now - DAY, 100_000, "SUCCESS", "SCM", "main");

        List<RankedPipeline> improved = ranker().mostImproved(now - 30 * DAY, now, now - 60 * DAY, now - 30 * DAY, 10);
        assertEquals(List.of("faster"), names(improved));
    }

    @Test
    void anAbortedRunIsNotFlakiness() {
        String[] results = {"SUCCESS", "ABORTED", "SUCCESS", "ABORTED", "SUCCESS", "NOT_BUILT", "SUCCESS"};
        for (int i = 0; i < results.length; i++) {
            store.insertBuild("steady", i + 1, now - (10 - i) * 60_000L, 1000, results[i], "SCM", "main");
        }
        String[] flaky = {"SUCCESS", "FAILURE", "SUCCESS", "FAILURE"};
        for (int i = 0; i < flaky.length; i++) {
            store.insertBuild("flaky", i + 1, now - (10 - i) * 60_000L, 1000, flaky[i], "SCM", "main");
        }

        assertEquals(List.of("flaky"),
                names(ranker().flakiestPipelines(now - DAY, now, 10)), "an aborted or skipped run between two successes is not a flip");
    }

    @Test
    void mostFailingRanksByRateNotByCount() {
        for (int i = 0; i < 100; i++) {
            store.insertBuild("busy", i + 1, now - i * 60_000L, 1000, i < 10 ? "FAILURE" : "SUCCESS", "SCM", "main");
            if (i < 90) store.insertBuild("busy-2", i + 1, now - i * 60_000L, 1000, i < 9 ? "FAILURE" : "SUCCESS", "SCM", "main");
        }
        store.insertBuild("broken", 1, now - 60_000L, 1000, "FAILURE", "SCM", "main");

        assertEquals(List.of("broken"), names(ranker().mostFailingPipelines(now - DAY, now, 1)));
    }

    @Test
    void mostFailingLeavesOutPipelinesThatNeverFailed() {
        store.insertBuild("steady", 1, now - 60_000L, 1000, "SUCCESS", "SCM", "main");
        store.insertBuild("broken", 1, now - 60_000L, 1000, "SUCCESS", "SCM", "main");
        store.insertBuild("broken", 2, now - 50_000L, 1000, "FAILURE", "SCM", "main");

        assertEquals(List.of("broken"), names(ranker().mostFailingPipelines(now - DAY, now, 10)));
    }

    @Test
    void mostFailingLeavesOutStagesThatNeverFailed() {
        long build = store.insertBuild("app", 1, now - 60_000L, 1000, "FAILURE", "SCM", "main");
        store.insertStage(build, "compile", 500, "SUCCESS");
        store.insertStage(build, "deploy", 500, "FAILURE");

        assertEquals(List.of("deploy"), ranker().mostFailingStages(now - DAY, now, 10).stream()
                .map(s -> s.stageName).collect(Collectors.toList()));
    }

    @Test
    void historyOfDeletedJobsDoesNotTakeRankingSlots() throws Exception {
        DoraGlobalConfiguration.get().setDashboardTopN(2);
        j.createFreeStyleProject("a");
        j.createFreeStyleProject("b");
        store.insertBuild("gone" + MetricsStore.DELETED_MARKER + "1", 1, now - 60_000L, 900_000, "SUCCESS", "SCM", "main");
        store.insertBuild("a", 1, now - 60_000L, 20_000, "SUCCESS", "SCM", "main");
        store.insertBuild("b", 1, now - 60_000L, 10_000, "SUCCESS", "SCM", "main");

        assertEquals(List.of("a", "b"), names(new DoraDashboardAction().getSlowestPipelines()));
    }

    @Test
    void linksWorkForNamesThatNeedEncoding() {
        DoraDashboardAction dashboard = new DoraDashboardAction();
        assertEquals("job/team/job/feature%252Fx", dashboard.jobUrl("team/feature%2Fx"));
        assertEquals("job/my%20app", dashboard.jobUrl("my app"));
        assertEquals("job/prod/job/api", dashboard.jobUrl("prod/api"));
    }

    @Test
    void abortedAndNotBuiltRunsCountInNoPipelineRanking() {
        store.insertBuild("app", 1, now - 40 * DAY, 100_000, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 2, now - 39 * DAY, 20_000, "ABORTED", "SCM", "main");
        store.insertBuild("app", 3, now - 5 * DAY, 80_000, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 4, now - 4 * DAY, 80_000, "FAILURE", "SCM", "main");
        store.insertBuild("app", 5, now - 3 * DAY, 80_000, "UNSTABLE", "SCM", "main");
        store.insertBuild("app", 6, now - 2 * DAY, 1_000, "ABORTED", "SCM", "main");
        store.insertBuild("app", 7, now - DAY, 0, "NOT_BUILT", "SCM", "main");
        store.insertBuild("never-finished", 1, now - DAY, 900_000, "ABORTED", "SCM", "main");
        long from = now - 30 * DAY;

        assertAll(
                () -> assertOnlyApp(80_000, ranker().slowestPipelines(from, now, 10)),
                () -> assertOnlyApp(100.0 / 3, ranker().mostFailingPipelines(from, now, 10)),
                () -> assertOnlyApp(20, ranker().mostImproved(from, now, now - 60 * DAY, from, 10)),
                () -> assertOnlyApp(100, ranker().flakiestPipelines(from, now, 10)));
    }

    @Test
    void abortedRunsCountInNoStageRanking() {
        long deployed = store.insertBuild("app", 1, now - 3 * DAY, 700_000, "SUCCESS", "SCM", "main");
        store.insertStage(deployed, "deploy", 600_000, "SUCCESS");
        // stopped during deploy, its stage stored as failed as release 65 stored it
        long stopped = store.insertBuild("app", 2, now - 2 * DAY, 20_000, "ABORTED", "SCM", "main");
        store.insertStage(stopped, "deploy", 10_000, "FAILURE");
        // lint failed and failFast stopped deploy
        long failFast = store.insertBuild("app", 3, now - DAY, 20_000, "FAILURE", "SCM", "main");
        store.insertStage(failFast, "lint", 5_000, "FAILURE");
        store.insertStage(failFast, "deploy", 5_000, "ABORTED");
        long from = now - 30 * DAY;

        assertAll(
                () -> assertEquals(List.of("deploy 10m 0s x1", "lint 5s x1"),
                        stages(ranker().slowestStages(from, now, 10))),
                () -> assertEquals(List.of("lint 100.0% x1"), stages(ranker().mostFailingStages(from, now, 10))));
    }

    private static List<String> stages(List<RankedStage> ranked) {
        return ranked.stream().map(s -> s.stageName + " " + s.displayValue + " x" + s.occurrences)
                .collect(Collectors.toList());
    }

    /** One row, worked out from the three runs of app that finished with a result. */
    private static void assertOnlyApp(double value, List<RankedPipeline> ranked) {
        assertEquals(List.of("app"), names(ranked));
        assertEquals(value, ranked.get(0).value, 0.001);
        assertEquals(3, ranked.get(0).buildCount);
    }
}
