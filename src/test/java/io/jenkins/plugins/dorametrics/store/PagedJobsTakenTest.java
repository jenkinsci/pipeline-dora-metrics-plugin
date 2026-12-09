package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A streamed read asks its sink which jobs to take once for every page, after that page has been
 * read, and hands over only their builds. So a sink can leave out a job renamed into a name of
 * the read since the read began, and the read goes on past a page that was left out whole.
 */
class PagedJobsTakenTest {

    private MetricsStore store;
    private long start;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp() {
        store = TestStores.pagedBy(TestStores.at(dir), 10);
        start = System.currentTimeMillis() - 3_600_000L;
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    /** Takes what it is handed, and answers each page's question with {@code perPage} of the page's number. */
    private static final class Sink implements MetricsStore.BuildSink {
        final List<MetricsStore.BuildRecord> builds = new ArrayList<>();
        final List<List<MetricsStore.StageRecord>> stages = new ArrayList<>();
        /** How many builds had been handed over at each question. */
        final List<Integer> handedAtQuestion = new ArrayList<>();
        final IntFunction<Predicate<String>> perPage;

        Sink(IntFunction<Predicate<String>> perPage) {
            this.perPage = perPage;
        }

        @Override
        public void start(long total) {
        }

        @Override
        public Predicate<String> jobsTaken() {
            handedAtQuestion.add(builds.size());
            return perPage.apply(handedAtQuestion.size());
        }

        @Override
        public void build(MetricsStore.BuildRecord build, List<MetricsStore.StageRecord> stages) {
            builds.add(build);
            this.stages.add(stages);
        }
    }

    /**
     * The rename runs right after the question for the second page. Asked before that page is
     * read, the answer would let the other job's builds through under the name, since the page
     * would then be read after the rename. Asked after, the page holds the job's own builds, and
     * the question for the third page sees the rename.
     */
    @Test
    void eachPageIsAskedAboutOnceItHasBeenRead() throws Exception {
        for (int i = 1; i <= 50; i++) {
            store.insertBuild("team/app", i, start + i * 2000L, 10, "SUCCESS", "SCM", "b-app");
            store.insertBuild("team/hidden", i, start + i * 2000L + 1000L, 10, "SUCCESS", "SCM", "b-hidden");
        }
        boolean[] renamed = {false};
        Sink sink = new Sink(page -> {
            boolean appIsItself = !renamed[0];
            if (page == 2) {
                assertTrue(store.renameJob("team/app", "team/app-old"));
                assertTrue(store.renameJob("team/hidden", "team/app"));
                renamed[0] = true;
            }
            return job -> appIsItself || !job.equals("team/app");
        });
        store.streamAllBuilds(0, Long.MAX_VALUE, JobScope.only(Set.of("team/app")), true, sink);

        List<Integer> numbers = new ArrayList<>();
        for (MetricsStore.BuildRecord b : sink.builds) {
            assertEquals("b-app", b.branch, "a build of the other job was handed over as " + b.jobName);
            numbers.add(b.buildNumber);
        }
        List<Integer> expected = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            expected.add(i);
        }
        assertEquals(expected, numbers);
        // once per page, before its builds: two pages of the job, then 31 builds of the other in
        // four pages, all left out, and the read went on to the end
        assertEquals(List.of(0, 10, 20, 20, 20, 20), sink.handedAtQuestion);
    }

    @Test
    void aPageLeftOutWholeDoesNotEndTheRead() throws Exception {
        for (int i = 1; i <= 45; i++) {
            store.insertBuild("job-" + (i % 3), i, start + i * 1000L, 10, "SUCCESS", "SCM", "main");
        }
        List<MetricsStore.BuildRecord> all = store.getAllBuilds(0, Long.MAX_VALUE);
        Sink sink = new Sink(page -> page == 2 ? job -> false : job -> !job.equals("job-1"));
        store.streamAllBuilds(0, Long.MAX_VALUE, JobScope.excluding(Set.of()), true, sink);

        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            boolean onPage2 = i >= 10 && i < 20;
            if (!onPage2 && !all.get(i).jobName.equals("job-1")) {
                expected.add(all.get(i).buildNumber);
            }
        }
        List<Integer> got = new ArrayList<>();
        sink.builds.forEach(b -> got.add(b.buildNumber));
        assertEquals(expected, got);
        assertEquals(5, sink.handedAtQuestion.size(), sink.handedAtQuestion.toString());
    }

    @Test
    void aBuildLeftOutTakesItsStagesWithIt() throws Exception {
        for (int i = 1; i <= 30; i++) {
            String job = i % 2 == 0 ? "left-out" : "kept";
            long id = store.insertBuild(job, i, start + i * 1000L, 100, "SUCCESS", "SCM", "main");
            store.insertStage(id, job + "-stage-" + i, 50, "SUCCESS");
        }
        Sink sink = new Sink(page -> job -> !job.equals("left-out"));
        store.streamBuildsFinishedBetween(0, Long.MAX_VALUE, Set.of(), sink);

        assertEquals(15, sink.builds.size());
        for (int i = 0; i < sink.builds.size(); i++) {
            MetricsStore.BuildRecord b = sink.builds.get(i);
            assertEquals("kept", b.jobName);
            assertEquals(1, sink.stages.get(i).size());
            assertEquals(b.id, sink.stages.get(i).get(0).buildId);
            assertEquals("kept-stage-" + b.buildNumber, sink.stages.get(i).get(0).stageName);
        }
    }
}
