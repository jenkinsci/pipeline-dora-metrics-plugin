package io.jenkins.plugins.dorametrics;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import io.jenkins.plugins.dorametrics.util.Period;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * While nothing changes during a request, every user gets the same figures as from leaving out
 * the job settings' exclusions and every recorded name the user may not read. The data holds a
 * deleted job's kept history, a recorded name with no job, a job the settings leave out, a
 * disabled job, rows under another case of a readable job's name, and users who may read
 * everything, part, nothing, only discover a folder, or read a job in a folder they may not read.
 */
@WithJenkins
class ReadableJobsParityTest {

    private static final List<String> USERS = List.of("admin", "reader", "alice", "bob", "carol", "dave");
    private static final List<String> PATTERNS = List.of(".*", "visible|pub/app|team/secret");
    private static final List<String> STAGES = List.of("unit-tests", "secret-stage", "gone-stage", "pub-stage",
            "skip-stage", "off-stage", "ghost-stage", "case-stage");

    private JenkinsRule j;
    private MetricsStore store;
    private DoraGlobalConfiguration config;
    /** The first day of the earlier of two 30-day periods, both well inside retention and before today. */
    private LocalDate first;

    @TempDir
    Path dir;

    private long startOf(int day) {
        return first.plusDays(day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
    }

    /** Builds a day apart from the given day, at 10:00, each with a stage and a commit. */
    private void builds(String job, String stage, String branch, int day, int count, long durationMs, String... results) {
        for (int i = 0; i < count; i++) {
            long at = startOf(day + i) + 10 * 3_600_000L;
            String result = results[i % results.length];
            long id = store.insertBuild(job, day * 100 + i + 1, at, durationMs + i * 1000L, result, "SCM", branch);
            store.insertStage(id, stage, durationMs / 2, result);
            store.insertCommit(id, "sha-" + job.hashCode() + "-" + day + "-" + i, "dev", at - 3_600_000L * (1 + i % 5));
        }
    }

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        first = LocalDate.now(ZoneOffset.UTC).minusDays(70);
        store = TestStores.at(dir);
        MetricsStore.setInstance(store);
        config = DoraGlobalConfiguration.get();
        config.setShowDeletedPipelinesInRankings(true);
        config.setExcludedJobPattern("skip-app");
        config.setIgnoreDisabledPipelines(true);

        j.createFreeStyleProject("visible");
        MockFolder team = j.createFolder("team");
        team.createProject(FreeStyleProject.class, "secret");
        FreeStyleProject gone = team.createProject(FreeStyleProject.class, "gone");
        j.createFolder("pub").createProject(FreeStyleProject.class, "app");
        j.createFreeStyleProject("skip-app");
        FreeStyleProject off = j.createFreeStyleProject("off-app");

        builds("visible", "unit-tests", "main", 2, 10, 300_000L, "SUCCESS", "FAILURE", "SUCCESS");
        builds("visible", "unit-tests", "main", 31, 20, 200_000L, "SUCCESS", "FAILURE", "SUCCESS", "SUCCESS");
        builds("team/secret", "secret-stage", "release-x", 3, 10, 500_000L, "SUCCESS");
        builds("team/secret", "secret-stage", "release-x", 32, 20, 400_000L, "FAILURE", "SUCCESS");
        builds("team/gone", "gone-stage", "gone-branch", 4, 10, 700_000L, "SUCCESS", "FAILURE");
        builds("team/gone", "gone-stage", "gone-branch", 33, 15, 600_000L, "SUCCESS", "FAILURE", "FAILURE");
        builds("pub/app", "pub-stage", "main", 34, 18, 100_000L, "SUCCESS", "UNSTABLE", "SUCCESS");
        builds("skip-app", "skip-stage", "main", 35, 10, 50_000L, "FAILURE");
        builds("off-app", "off-stage", "main", 36, 10, 60_000L, "SUCCESS", "FAILURE");
        builds("ghost-app", "ghost-stage", "main", 37, 10, 70_000L, "SUCCESS", "FAILURE");
        builds("Visible", "case-stage", "main", 38, 10, 80_000L, "SUCCESS");
        gone.delete();
        off.disable();

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ).everywhere().to("reader")
                .grant(Jenkins.READ).everywhere().to("alice", "bob", "carol", "dave")
                .grant(Item.READ).onPaths("visible", "pub", "pub/.*", "off-app", "skip-app").to("alice")
                .grant(Item.DISCOVER).onPaths("team", "team/.*").to("carol")
                .grant(Item.READ).onPaths("team/secret").to("dave"));
    }

    /** What the job settings leave out, plus every recorded name the current user may not read. */
    private Set<String> leftOutByName() {
        Set<String> leftOut = new HashSet<>(JobVisibility.excludedForEveryone(config, store));
        for (String name : store.getAllJobNames()) {
            if (!JobVisibility.canRead(name)) {
                leftOut.add(name);
            }
        }
        return leftOut;
    }

    private static String metric(DoraCalculator.DoraMetric m) {
        return m.name + " " + m.displayValue + " " + m.band + " " + m.rawValue;
    }

    private static void pipelines(List<String> out, String list, List<PipelineRanker.RankedPipeline> ranked) {
        for (PipelineRanker.RankedPipeline p : ranked) {
            out.add(list + " " + p.jobName + " " + p.value + " " + p.displayValue + " " + p.buildCount);
        }
    }

    private static void stages(List<String> out, String list, List<PipelineRanker.RankedStage> ranked) {
        for (PipelineRanker.RankedStage s : ranked) {
            out.add(list + " " + s.stageName + " " + s.value + " " + s.displayValue + " " + s.occurrences);
        }
    }

    /** Every figure the cards, charts and rankings are built from, for both periods. */
    private List<String> figures(DoraCalculator calc, PipelineRanker ranker) {
        List<String> out = new ArrayList<>();
        long[][] periods = {{startOf(30), startOf(60) - 1}, {startOf(0), startOf(30) - 1}};
        for (long[] p : periods) {
            for (String pattern : PATTERNS) {
                out.add(metric(calc.deploymentFrequency(p[0], p[1], pattern)));
                out.add(metric(calc.leadTimeForChanges(p[0], p[1], pattern)));
                out.add(metric(calc.medianTimeToRestore(p[0], p[1], pattern)));
                out.add(metric(calc.changeFailureRate(p[0], p[1], pattern)));
            }
            calc.dailyMetrics(p[0], p[1], ".*", ZoneOffset.UTC).forEach((date, day) -> out.add(date + " "
                    + day.deployments() + " " + day.changeFailureRate() + " " + day.leadTimeMs() + " " + day.restoreTimeMs()));
            pipelines(out, "slowest", ranker.slowestPipelines(p[0], p[1], Integer.MAX_VALUE));
            pipelines(out, "failing", ranker.mostFailingPipelines(p[0], p[1], Integer.MAX_VALUE));
            pipelines(out, "flakiest", ranker.flakiestPipelines(p[0], p[1], Integer.MAX_VALUE));
            stages(out, "slowest stage", ranker.slowestStages(p[0], p[1], 50));
            stages(out, "failing stage", ranker.mostFailingStages(p[0], p[1], 50));
        }
        pipelines(out, "improved", ranker.mostImproved(startOf(30), startOf(60) - 1, startOf(0), startOf(30) - 1,
                Integer.MAX_VALUE));
        return out;
    }

    private static List<String> rows(List<MetricsStore.BuildRecord> builds) {
        List<String> rows = new ArrayList<>();
        for (MetricsStore.BuildRecord b : builds) {
            rows.add(b.jobName + " #" + b.buildNumber + " " + b.timestamp + " " + b.result + " " + b.branch);
        }
        return rows;
    }

    @Test
    void everyUserGetsTheSameFiguresAsFromTheNamesTheyMayNotRead() throws Exception {
        Map<String, List<String>> figuresByUser = new LinkedHashMap<>();
        for (String user : USERS) {
            try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
                Set<String> leftOut = leftOutByName();
                List<String> expected = figures(new DoraCalculator(store, config, leftOut), new PipelineRanker(store, leftOut));
                List<String> actual = figures(new DoraCalculator(store, config), new PipelineRanker(store));
                assertEquals(expected, actual, user);
                figuresByUser.put(user, actual);
            }
        }
        String admin = figuresByUser.get("admin").toString();
        String alice = figuresByUser.get("alice").toString();
        assertTrue(admin.contains("secret-stage") && admin.contains("gone-stage") && admin.contains("ghost-stage"), admin);
        assertFalse(admin.contains("skip-stage") || admin.contains("off-stage"), admin);
        assertTrue(alice.contains("pub-stage") && alice.contains("unit-tests"), alice);
        assertFalse(alice.contains("secret-stage") || alice.contains("gone-stage") || alice.contains("ghost-stage")
                || alice.contains("case-stage") || alice.contains("skip-stage") || alice.contains("off-stage"), alice);
        for (String user : List.of("bob", "carol", "dave")) {
            String figures = figuresByUser.get(user).toString();
            assertTrue(STAGES.stream().noneMatch(figures::contains), user + " " + figures);
        }
    }

    @Test
    void everyUserExportsTheSameBuildsAsFromTheNamesTheyMayNotRead() throws Exception {
        String from = first.toString();
        String to = first.plusDays(59).toString();
        Period period = Period.of(null, from, to, "UTC", 90, System.currentTimeMillis());
        for (String user : USERS) {
            List<String> expected;
            try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
                expected = rows(store.getAllBuilds(period.fromMs, period.toMs, leftOutByName()));
            }
            JenkinsRule.WebClient wc = j.createWebClient().login(user);
            JSONObject export = JSONObject.fromObject(wc.goTo("dora-api/export?from=" + from + "&to=" + to + "&tz=UTC",
                    null).getWebResponse().getContentAsString());
            List<String> actual = new ArrayList<>();
            JSONArray builds = export.getJSONArray("builds");
            for (int i = 0; i < builds.size(); i++) {
                JSONObject b = builds.getJSONObject(i);
                actual.add(b.getString("job") + " #" + b.getInt("build") + " " + b.getLong("timestamp") + " "
                        + b.getString("result") + " " + b.getString("branch"));
            }
            assertEquals(expected, actual, user);
            if (user.equals("alice")) {
                assertEquals(10 + 20 + 18, actual.size(), actual.toString());
            }
        }
    }
}
