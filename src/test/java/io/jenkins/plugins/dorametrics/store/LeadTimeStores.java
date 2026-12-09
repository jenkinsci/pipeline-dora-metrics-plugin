package io.jenkins.plugins.dorametrics.store;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Small stores full of what makes lead time hard, written through the store's own write
 * methods, and the lead time query as release 72 ships it, to compare against.
 */
final class LeadTimeStores {

    static final String[] JOBS = {"a", "A", "a/b", "a%2Fb", "c.d", "c+d", "(x)[y]{z}", "x@deleted-123",
            "é😀/main", "never-green", "solo"};
    private static final String[] RESULTS = {"SUCCESS", "SUCCESS", "SUCCESS", "FAILURE", "FAILURE", "UNSTABLE",
            "ABORTED", "NOT_BUILT"};
    private static final String[] BRANCHES = {null, "", "main", "master", "dev", "feature/x"};
    private static final String[] BRANCH_PATTERNS = {null, null, "main|master", "ma.*", "dev"};
    /** A job pattern that does not compile. */
    static final String INVALID_PATTERN = "(";

    private LeadTimeStores() {}

    static String url(Path db) {
        return "jdbc:sqlite:" + db;
    }

    /**
     * A store whose builds are recorded in random order, as an import does, many at the same
     * time, some recorded again with another result or time, with commits at 0, before 0, after
     * the build and added later, on null, empty and named branches.
     */
    static MetricsStore random(Path db, Random r) {
        MetricsStore store = new MetricsStore(url(db));
        List<Object[]> builds = new ArrayList<>();
        for (String job : JOBS) {
            int n = r.nextInt(job.equals("solo") ? 3 : 40);
            for (int k = 1; k <= n; k++) {
                long ts = 1000L * r.nextInt(job.equals("a") ? 30 : 120);
                String result = job.equals("never-green") ? "FAILURE" : RESULTS[r.nextInt(RESULTS.length)];
                builds.add(new Object[] {job, k, ts, result});
            }
        }
        Collections.shuffle(builds, r);
        for (Object[] b : builds) {
            long id = record(store, r, b);
            if (r.nextInt(20) == 0 && id > 0) {
                store.insertCommit(id, "late" + r.nextInt(100), null, (long) b[2] - 1000L * r.nextInt(60));
            }
            if (r.nextInt(10) == 0) {
                b[3] = RESULTS[r.nextInt(RESULTS.length)];
                if (r.nextInt(3) == 0) {
                    b[2] = 1000L * r.nextInt(120);
                }
                record(store, r, b);
            }
        }
        return store;
    }

    private static long record(MetricsStore store, Random r, Object[] b) {
        List<MetricsStore.CommitRow> commits = new ArrayList<>();
        int count = r.nextInt(4);
        for (int i = 0; i < count; i++) {
            int kind = r.nextInt(16);
            long ts = kind == 0 || kind == 1 ? 0
                    : kind == 2 ? -1000L * r.nextInt(5)
                    : (long) b[2] - 1000L * r.nextInt(50) + r.nextInt(999);
            commits.add(new MetricsStore.CommitRow("sha" + r.nextInt(1000), null, ts));
        }
        return store.recordBuild((String) b[0], (int) b[1], (long) b[2], 1000L * r.nextInt(20), (String) b[3],
                "SCM", BRANCHES[r.nextInt(BRANCHES.length)], List.of(), commits);
    }

    /** A query on a random store: window, job pattern, jobs in scope and production branches. */
    record Query(long from, long to, String jobPattern, JobScope scope, String scopeText, String branchPattern) {

        static Query random(Random r) {
            long from = 1000L * (r.nextInt(140) - 10) + (r.nextBoolean() ? 0 : r.nextInt(1000));
            long to = from + 1000L * r.nextInt(130) + (r.nextBoolean() ? 0 : r.nextInt(1000));
            if (r.nextInt(25) == 0) {
                long swap = from;
                from = to;
                to = swap;
            }
            String pattern = switch (r.nextInt(9)) {
                case 0 -> null;
                case 1, 2 -> ".*";
                case 3, 4 -> "^" + Pattern.quote(JOBS[r.nextInt(JOBS.length)]) + "$";
                case 5 -> "a.*";
                case 6 -> "c.d";
                case 7 -> r.nextInt(10) == 0 ? INVALID_PATTERN : "nothing-matches";
                default -> "(?i)a";
            };
            Set<String> names = new HashSet<>();
            for (String job : JOBS) {
                if (r.nextBoolean()) names.add(job);
            }
            JobScope scope;
            String scopeText;
            switch (r.nextInt(3)) {
                case 0 -> {
                    scope = JobScope.excluding(names);
                    scopeText = "excluding " + names;
                }
                case 1 -> {
                    scope = JobScope.only(names);
                    scopeText = "only " + names;
                }
                default -> {
                    scope = JobScope.excluding(Set.of());
                    scopeText = "all";
                }
            }
            return new Query(from, to, pattern, scope, scopeText,
                    BRANCH_PATTERNS[r.nextInt(BRANCH_PATTERNS.length)]);
        }

        @Override
        public String toString() {
            return "from=" + from + " to=" + to + " job=" + jobPattern + " scope=" + scopeText
                    + " branch=" + branchPattern;
        }
    }

    /** Lead times as release 72 works them out, its query kept as it shipped. */
    static List<long[]> leadTimes72(String url, long fromMs, long toMs, String jobPattern, JobScope scope,
                                    String branchPattern) throws SQLException {
        List<long[]> rows = new ArrayList<>();
        boolean filtered = jobPattern != null && !".*".equals(jobPattern);
        String sql = "WITH ordered AS ("
                + " SELECT id, job_name, timestamp, duration_ms, result,"
                + " COALESCE(SUM(CASE WHEN result = 'SUCCESS' THEN 1 ELSE 0 END) OVER ("
                + " PARTITION BY job_name ORDER BY timestamp, id"
                + " ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS deployment"
                + " FROM builds WHERE 1 = 1" + branchCondition("branch", branchPattern) + "),"
                + " first_commits AS ("
                + " SELECT o.job_name, o.deployment, MIN(c.timestamp) AS first_commit"
                + " FROM ordered o INNER JOIN commits c ON c.build_id = o.id"
                + " WHERE c.timestamp > 0 GROUP BY o.job_name, o.deployment)"
                + " SELECT d.timestamp, (d.timestamp + d.duration_ms) - f.first_commit FROM ordered d"
                + " INNER JOIN first_commits f ON f.job_name = d.job_name AND f.deployment = d.deployment"
                + " WHERE d.result = 'SUCCESS' AND d.timestamp BETWEEN ? AND ?"
                + (filtered ? " AND d.job_name REGEXP ?" : "")
                + scope.condition("d.job_name");
        try (Connection conn = open(url);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            if (branchPattern != null) {
                ps.setString(index++, branchPattern);
            }
            ps.setLong(index++, fromMs);
            ps.setLong(index++, toMs);
            if (filtered) {
                ps.setString(index++, jobPattern);
            }
            scope.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new long[] {rs.getLong(1), rs.getLong(2)});
                }
            }
        } catch (SQLException e) {
            // release 72 logs a failed query and answers the rows read so far, none for a pattern that does not compile
            if (!INVALID_PATTERN.equals(jobPattern)) {
                throw e;
            }
        }
        return rows;
    }

    private static String branchCondition(String column, String branchPattern) {
        if (branchPattern == null) return "";
        return " AND (" + column + " IS NULL OR " + column + " = '' OR " + column + " REGEXP ?)";
    }

    private static Connection open(String url) throws SQLException {
        Connection conn = DriverManager.getConnection(url);
        org.sqlite.Function.create(conn, "REGEXP", new org.sqlite.Function() {
            @Override
            protected void xFunc() throws SQLException {
                String regex = value_text(0);
                String value = value_text(1);
                if (regex == null || value == null) {
                    result();
                    return;
                }
                result(Pattern.compile(regex).matcher(value).matches() ? 1 : 0);
            }
        });
        return conn;
    }

    /** Rows as text in a fixed order, so two answers compare whatever order the rows came in. */
    static String key(List<long[]> rows) {
        List<long[]> sorted = new ArrayList<>(rows);
        sorted.sort((x, y) -> x[0] != y[0] ? Long.compare(x[0], y[0]) : Long.compare(x[1], y[1]));
        StringBuilder sb = new StringBuilder();
        for (long[] row : sorted) sb.append(row[0]).append(':').append(row[1]).append(',');
        return sb.toString();
    }

    /** The average as the store works it out from its rows. */
    static double average(List<long[]> rows) {
        return rows.stream().mapToLong(row -> row[1]).average().orElse(0);
    }
}
