package io.jenkins.plugins.dorametrics.store;

import java.util.ArrayList;
import java.util.List;

/**
 * Builds and stages as the recorder stores them for six kinds of Jenkinsfile, recorded on a real
 * Jenkins: a pipeline that deploys to staging, then production, then two regions in parallel, one
 * whose deploy stage fails, one whose smoke test fails after the deploy, one whose deploy stage is
 * skipped by {@code when}, and a scripted one. A skipped stage leaves no row.
 */
public final class ProbeBuilds {

    private ProbeBuilds() {}

    /** How many times {@code store} counted production deployments, for the tests outside its package. */
    public static long stageCountsRead(MetricsStore store) {
        return store.stageCountsRead.get();
    }

    /** The eleven builds, each a minute apart, the first at {@code start}. */
    public static void record(MetricsStore store, long start) {
        long at = start;
        for (int n = 1; n <= 3; n++) {
            build(store, "app-deploy", n, at += 60_000, "SUCCESS", "Regional=SUCCESS", "Deploy to production-eu=SUCCESS",
                    "Deploy to production=SUCCESS", "Deploy to staging=SUCCESS", "Build=SUCCESS",
                    "Deploy to production-us=SUCCESS");
        }
        for (int n = 1; n <= 2; n++) {
            build(store, "app-deploy-fails", n, at += 60_000, "FAILURE", "Deploy to production=FAILURE", "Build=SUCCESS");
            build(store, "app-pr-skip", n, at += 60_000, "SUCCESS", "Build=SUCCESS");
            build(store, "app-scripted", n, at += 60_000, "SUCCESS", "Deploy to production=SUCCESS", "Build=SUCCESS");
            build(store, "app-smoke-fails", n, at += 60_000, "FAILURE", "Smoke test=FAILURE", "Deploy to production=SUCCESS",
                    "Build=SUCCESS");
        }
    }

    /** One build of 30 seconds with its stages, each given as {@code name=RESULT}, and no commits. */
    public static long build(MetricsStore store, String job, int number, long at, String result, String... stages) {
        return build(store, job, number, at, 30_000, result, null, List.of(), stages);
    }

    /** One build with its branch, its commits and its stages, each given as {@code name=RESULT}. */
    public static long build(MetricsStore store, String job, int number, long at, long durationMs, String result,
                             String branch, List<MetricsStore.CommitRow> commits, String... stages) {
        List<MetricsStore.StageRow> rows = new ArrayList<>();
        for (String stage : stages) {
            int split = stage.lastIndexOf('=');
            rows.add(new MetricsStore.StageRow(stage.substring(0, split), 5_000, stage.substring(split + 1)));
        }
        return store.recordBuild(job, number, at, durationMs, result, "SCM", branch, rows, commits);
    }

    /**
     * Waits until the background check of {@code store} has an answer for every stage name and job
     * name against the pattern it was last handed, for tests outside this package. Stage mode
     * reads leave out what it has not reached.
     */
    public static void classifyNow(MetricsStore store) {
        try {
            if (!store.classifyNow(60_000)) {
                throw new AssertionError("the stage names were not all checked within a minute");
            }
        } catch (AssertionError | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError("the stage name check failed", e);
        }
    }

    /** Runs {@code hook} as the background check of {@code store} starts to test each name, for tests outside this package. */
    public static void beforeTesting(MetricsStore store, Runnable hook) {
        store.beforeNameTest = hook;
    }

    /** Runs {@code hook} as each stage mode read of {@code store} starts, for tests outside this package. */
    public static void beforeStageRead(MetricsStore store, Runnable hook) {
        store.beforeStageRead = hook;
    }

    /** The pattern the background check of {@code store} was last handed, or null with the box unchecked. */
    public static String stagePatternHandedTo(MetricsStore store) {
        return store.classifier.pattern();
    }

    /**
     * Hands {@code store} {@code pattern} and lets the background check go only as far as
     * stage row {@code stagesUpTo}, so builds recorded after that stay not checked yet.
     */
    public static void classifyUpTo(MetricsStore store, String pattern, long stagesUpTo) {
        store.classifier.stagesLimit = stagesUpTo;
        store.classifier.buildsLimit = Long.MAX_VALUE;
        classifyNow(store, pattern);
    }

    /** Hands {@code store} {@code pattern}, or null for every build, and waits as above. */
    public static void classifyNow(MetricsStore store, String pattern) {
        store.useStagePattern(pattern);
        classifyNow(store);
    }
}
