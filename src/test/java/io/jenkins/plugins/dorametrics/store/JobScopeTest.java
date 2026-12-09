package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** The SQL a scope writes, and the rows it selects on a real store. */
class JobScopeTest {

    private static final List<String> JOBS = List.of("a", "b", "folder/it's \"quoted\"", "null", "Ünï/çødé", "A");

    @TempDir
    Path dir;

    private MetricsStore store() {
        MetricsStore store = new MetricsStore("jdbc:sqlite:" + dir.resolve("metrics.db"));
        for (String job : JOBS) {
            long id = store.insertBuild(job, 1, 1_000L, 10, "SUCCESS", "SCM", "main");
            store.insertStage(id, "stage-" + job, 5, "SUCCESS");
        }
        return store;
    }

    private static Set<String> jobs(List<MetricsStore.BuildRecord> builds) {
        return builds.stream().map(b -> b.jobName).collect(Collectors.toSet());
    }

    private static Set<String> names(String... names) {
        Set<String> set = new HashSet<>(List.of(names));
        set.add(null);
        set.add("");
        return set;
    }

    @Test
    void excludingWritesNotInAndOnlyWritesAnAllowList() {
        assertEquals(" AND job_name NOT IN (?,?)", JobScope.excluding(Set.of("x", "y")).condition("job_name"));
        assertEquals("", JobScope.excluding(Collections.emptySet()).condition("job_name"));
        assertEquals("", JobScope.excluding(null).condition("job_name"));
        assertEquals(" AND +b.job_name IN (?,?,?)", JobScope.only(Set.of("x", "y", "z")).condition("b.job_name"));
        assertEquals(" AND 0", JobScope.only(Collections.emptySet()).condition("job_name"));
        assertEquals(" AND 0", JobScope.only(null).condition("job_name"));
    }

    @Test
    void anEmptyAllowListCoversNoJobAndNoExclusionsCoverEveryJob() {
        MetricsStore store = store();
        assertEquals(Set.of(), jobs(store.getAllBuilds(0, 2_000, JobScope.only(Collections.emptySet()))));
        assertEquals(0, store.countTotalBuilds(0, 2_000, ".*", JobScope.only(names()), null));
        assertEquals(Set.copyOf(JOBS), jobs(store.getAllBuilds(0, 2_000, JobScope.excluding(names()))));
    }

    @Test
    void namesAreBoundExactlyAndCaseMatters() {
        MetricsStore store = store();
        Set<String> only = names("folder/it's \"quoted\"", "null", "Ünï/çødé", "a");
        assertEquals(Set.of("folder/it's \"quoted\"", "null", "Ünï/çødé", "a"),
                jobs(store.getAllBuilds(0, 2_000, JobScope.only(only))));
        assertEquals(Set.of("b", "A"), jobs(store.getAllBuilds(0, 2_000, JobScope.excluding(only))));
        assertEquals(1, store.countTotalBuilds(0, 2_000, ".*", JobScope.only(Set.of("A")), null));
        assertEquals(List.of("stage-A"), store.getStageStats(0, 2_000, 10, "avg_dur DESC", JobScope.only(Set.of("A")))
                .stream().map(s -> s.stageName).collect(Collectors.toList()));
    }

    @Test
    void theSetOverloadsReadAsBefore() {
        MetricsStore store = store();
        Set<String> excluded = names("a", "Ünï/çødé");
        assertEquals(jobs(store.getAllBuilds(0, 2_000, JobScope.excluding(excluded))),
                jobs(store.getAllBuilds(0, 2_000, excluded)));
        assertEquals(4, store.countTotalBuilds(0, 2_000, ".*", excluded));
        assertEquals(4, store.getJobStats(0, 2_000, 10, "avg_dur DESC", excluded).size());
        assertEquals(4, store.getBuildsFinishedBetween(0, 2_000, excluded).size());
    }
}
