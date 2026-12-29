package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The queries that count production deployments, and the one that finds failed deployments still
 * open, search an index at every step, as the lead time query does, so a period costs what its
 * builds cost and not what the whole store holds.
 */
class ProductionStagePlanTest {

    private static final String PATTERN = "(?i).*deploy.*prod.*";

    @TempDir
    Path dir;

    private List<String> plan(String sql) throws SQLException {
        new MetricsStore("jdbc:sqlite:" + dir.resolve("plan.db")).close();
        List<String> lines = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("plan.db"))) {
            org.sqlite.Function.create(conn, "REGEXP", new org.sqlite.Function() {
                @Override
                protected void xFunc() {
                }
            });
            try (PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
                int params = ps.getParameterMetaData().getParameterCount();
                for (int i = 1; i <= params; i++) ps.setNull(i, Types.NULL);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) lines.add(rs.getString(4));
                }
            }
        }
        return lines;
    }

    private static void searchesOnly(List<String> plan, String which) {
        for (String line : plan) {
            assertFalse(line.matches("SCAN (builds|b|s|f|n|c|commits|stages|stg|stg_any|jb|js|stg_ok)\\b.*"), "a whole table is read, " + which);
            assertFalse(line.contains("idx_builds_result"), which);
        }
    }

    /**
     * Each build's stages are read through idx_stages_build, and the stage rows past the mark
     * through their ids, unless the answers are behind and every build is pending without reading.
     */
    private static void readsStagesByBuild(List<String> plan, MetricsStore.StageMarks marks, String which) {
        if (!marks.behind) {
            assertTrue(plan.stream().anyMatch(l -> l.matches("SEARCH stg USING (COVERING )?INDEX idx_stages_build \\(build_id=\\?\\)")),
                    which);
            assertTrue(plan.stream().anyMatch(l -> l.matches("SEARCH stg_any USING (COVERING )?INDEX idx_stages_build \\(build_id=\\?\\)")),
                    which);
            assertTrue(plan.stream().anyMatch(l -> l.matches("SEARCH stages USING INTEGER PRIMARY KEY \\(rowid>\\?\\)")), which);
        }
        for (String line : plan) {
            assertFalse(line.matches("SCAN (stg|stg_any)\\b.*"), which);
        }
    }

    @Test
    void everyStepSearchesAnIndex() throws SQLException {
        // answers caught up to a mark, and answers for another pattern
        MetricsStore.StageMarks[] marks = {new MetricsStore.StageMarks(false, 0), new MetricsStore.StageMarks(true, 0)};
        // not an empty allow list: its AND 0 is tested once, before SQLite reads anything
        JobScope[] scopes = {JobScope.excluding(Set.of()), JobScope.excluding(Set.of("x", "y")), JobScope.only(Set.of("x", "y"))};
        for (MetricsStore.StageMarks mark : marks) {
            for (JobScope scope : scopes) {
                for (boolean flag : new boolean[] {false, true}) {
                    for (String branch : new String[] {null, "main"}) {
                        String which = "behind=" + mark.behind + " scope=" + scope.condition("job_name")
                                + " flag=" + flag + " branch=" + branch + ": ";

                        List<String> count = plan(MetricsStore.countStageDeploymentsSql(flag, scope, branch, mark));
                        searchesOnly(count, which + count);
                        // behind, every build is pending, so the index alone may cover the read
                        assertTrue(count.stream().anyMatch(l -> l.matches("SEARCH b USING " + (mark.behind ? "(COVERING )?" : "")
                                + "INDEX idx_builds_timestamp \\(timestamp>\\? AND timestamp<\\?\\)")), which + count);
                        readsStagesByBuild(count, mark, which + count);

                        List<String> deployments = plan(MetricsStore.stageDeploymentsSql(flag, scope, mark));
                        searchesOnly(deployments, which + deployments);
                        assertTrue(deployments.contains(flag
                                ? "SEARCH b USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"
                                : "SEARCH b USING INDEX idx_builds_timestamp (timestamp>? AND timestamp<?)"), which + deployments);
                        readsStagesByBuild(deployments, mark, which + deployments);

                        for (boolean byName : new boolean[] {false, true}) {
                            List<String> open = plan(MetricsStore.failureStreaksOpenAtSql(byName, flag, scope, branch, mark));
                            String openWhich = which + "byName=" + byName + " open failures: " + open;
                            searchesOnly(open, openWhich);
                            assertTrue(open.contains(byName
                                    ? "SEARCH builds USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"
                                    : "SEARCH builds USING INDEX idx_builds_timestamp (timestamp>? AND timestamp<?)"), openWhich);
                            assertTrue(open.contains("SEARCH s USING INDEX idx_builds_job_time (job_name=? AND timestamp<?)"), openWhich);
                            assertTrue(open.contains("SEARCH f USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"),
                                    openWhich);
                            readsStagesByBuild(open, mark, openWhich);

                            // the default mode, where every successful build is a deployment
                            List<String> openDefault = plan(MetricsStore.failureStreaksOpenAtSql(byName, flag, scope, branch, null));
                            String openDefaultWhich = which + "byName=" + byName + " open failures, default mode: " + openDefault;
                            searchesOnly(openDefault, openDefaultWhich);
                            assertTrue(openDefault.contains(byName
                                    ? "SEARCH builds USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"
                                    : "SEARCH builds USING INDEX idx_builds_timestamp (timestamp>? AND timestamp<?)"), openDefaultWhich);
                            assertTrue(openDefault.contains("SEARCH s USING INDEX idx_builds_job_time (job_name=? AND timestamp<?)"),
                                    openDefaultWhich);
                            assertTrue(openDefault.contains("SEARCH n USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"),
                                    openDefaultWhich);
                            assertTrue(openDefault.contains("SEARCH f USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"),
                                    openDefaultWhich);

                            List<String> lead = plan(MetricsStore.leadTimesSql(byName, flag, scope, branch, mark));
                            String leadWhich = which + "byName=" + byName + ": " + lead;
                            searchesOnly(lead, leadWhich);
                            assertTrue(lead.contains(byName
                                    ? "SEARCH builds USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"
                                    : "SEARCH builds USING INDEX idx_builds_timestamp (timestamp>? AND timestamp<?)"), leadWhich);
                            assertTrue(lead.contains("SEARCH s USING INDEX idx_builds_job_time (job_name=? AND timestamp<?)"), leadWhich);
                            assertTrue(lead.contains("SEARCH b USING INDEX idx_builds_job_time (job_name=? AND timestamp>? AND timestamp<?)"),
                                    leadWhich);
                            readsStagesByBuild(lead, mark, leadWhich);
                        }

                        // the builds after the end of a period that can still decide a recovery
                        // in it, one query for all the jobs, in both modes
                        for (MetricsStore.StageMarks decidingMark : new MetricsStore.StageMarks[] {mark, null}) {
                            List<String> deciding = plan(MetricsStore.decidingAfterEndSql(2, scope, branch, decidingMark));
                            String decidingWhich = which + "deciding after the end, stageMode="
                                    + (decidingMark != null) + ": " + deciding;
                            searchesOnly(deciding, decidingWhich);
                            assertTrue(deciding.stream().anyMatch(l -> l.matches(
                                    "SEARCH f USING (COVERING )?INDEX idx_builds_job_time \\(job_name=\\? AND timestamp>\\?.*\\)")),
                                    decidingWhich);
                            if (decidingMark != null) {
                                readsStagesByBuild(deciding, decidingMark, decidingWhich);
                            }
                        }
                    }
                }
            }
        }
    }

    /** Whether the plan works the subquery out on its own, rather than copying it into the outer query. */
    private static boolean keepsTheSubquery(List<String> plan) {
        return plan.stream().anyMatch(l -> l.startsWith("CO-ROUTINE") || l.startsWith("MATERIALIZE"));
    }

    @Test
    void theCountAndTheListWorkEachBuildsResultOutOnce() throws SQLException {
        MetricsStore.StageMarks mark = new MetricsStore.StageMarks(false, 0);
        JobScope all = JobScope.excluding(Set.of());
        String count = MetricsStore.countStageDeploymentsSql(false, all, null, mark);
        String list = MetricsStore.stageDeploymentsSql(false, all, mark);
        List<String> countPlan = plan(count);
        List<String> listPlan = plan(list);
        assertTrue(keepsTheSubquery(countPlan), "the count works each build's result out once, not once a SUM: " + countPlan);
        assertTrue(keepsTheSubquery(listPlan), "the list works it out once, not again in its filter: " + listPlan);
        // what LIMIT -1 is there for: without it SQLite copies the result into each use
        assertFalse(keepsTheSubquery(plan(count.replace(" LIMIT -1)", ")"))), "the count without LIMIT -1 is flattened");
        assertFalse(keepsTheSubquery(plan(list.replace(" LIMIT -1)", ")"))), "the list without LIMIT -1 is flattened");
    }

    /**
     * Whether the plan works the subquery of the outer query out on its own. The open failure query
     * also runs its jobs CTE as a co-routine, so only the subquery's own counts here.
     */
    private static boolean keepsTheOuterSubquery(List<String> plan) {
        return plan.stream().anyMatch(l -> l.matches("(CO-ROUTINE|MATERIALIZE) \\(subquery-\\d+\\)"));
    }

    @Test
    void theOpenFailuresWorkEachBuildsResultOutOnce() throws SQLException {
        String open = MetricsStore.failureStreaksOpenAtSql(false, false, JobScope.excluding(Set.of()), null,
                new MetricsStore.StageMarks(false, 0));
        List<String> plan = plan(open);
        assertTrue(keepsTheOuterSubquery(plan), "each build's result is worked out once, not once for each column: " + plan);
        assertFalse(keepsTheOuterSubquery(plan(open.replace(" LIMIT -1)", ")"))), "without LIMIT -1 it is flattened");
    }
}
