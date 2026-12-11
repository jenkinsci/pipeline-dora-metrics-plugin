package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.store.ExportData;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore.BuildRecord;
import io.jenkins.plugins.dorametrics.store.TestStores;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CSV and JSON exports are, byte for byte, what building the whole answer in memory gave,
 * for every user's view of the same builds. The expected bytes come from release 72's query and
 * writer, kept in this test, so a change in this release's reads, scope or escaping shows.
 */
@WithJenkins
class ExportBytesTest {

    private JenkinsRule j;
    private MetricsStore store;
    private LocalDate first;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        store = TestStores.at(dir);
        MetricsStore.setInstance(store);
        // the jobs come first: creating a job detaches builds already recorded under its name
        j.createFreeStyleProject("app");
        j.createFolder("team").createProject(FreeStyleProject.class, "svc");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice", "nobody")
                .grant(Item.READ).onPaths("app").to("alice"));

        first = LocalDate.now(ZoneOffset.UTC).minusDays(40);
        long from = first.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        ExportData.seed(store, new Random(67), 900, from + 3_600_000L, from + 20 * 86_400_000L);
        // the narrow period below holds exactly one build
        store.insertBuild("app", 5000, from + 30 * 86_400_000L + 3_600_000L, 1000, "SUCCESS", null, null);
        DoraGlobalConfiguration.get().setExcludedJobPattern("a,b|semi;colon");
    }

    /** A build as release 72's export read it. */
    private record Row(String job, int build, long timestamp, long durationMs, String result, String trigger,
                       String branch) {}

    /**
     * Every text the seed records that is not written as it is, and the cell it is written as.
     * 72 wrote '\ttab without quotes. A tab is quoted since release 96, as it separates cells too.
     */
    private static final Map<String, String> CELLS = Map.ofEntries(
            Map.entry("a,b", "\"a,b\""),
            Map.entry("q\"uote", "\"q\"\"uote\""),
            Map.entry("=cmd", "'=cmd"),
            Map.entry("+x", "'+x"),
            Map.entry("-y", "'-y"),
            Map.entry("@z", "'@z"),
            Map.entry("\ttab", "\"'\ttab\""),
            Map.entry("semi;colon", "\"semi;colon\""),
            Map.entry("line\nbreak", "\"line\nbreak\""),
            Map.entry("cr\rx", "\"cr\rx\""),
            Map.entry("\uFF1Dwide", "'\uFF1Dwide"),
            Map.entry("{\"a\":1}", "\"{\"\"a\"\":1}\""),
            Map.entry("[1,2]", "\"[1,2]\""),
            Map.entry("=1+1", "'=1+1"),
            Map.entry("\"q\"", "\"\"\"q\"\"\""));

    private static String cell(String value) {
        return value == null ? "" : CELLS.getOrDefault(value, value);
    }

    /** What release 72 answered: the whole period read into a list, then written in one piece. */
    private static String csv72(List<Row> builds) {
        StringBuilder csv = new StringBuilder();
        csv.append("job_name,build_number,timestamp,duration_ms,result,trigger_type,branch\n");
        for (Row b : builds) {
            csv.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%s,%s,%s",
                    cell(b.job()), b.build(), b.timestamp(), b.durationMs(),
                    cell(b.result()), cell(b.trigger()), cell(b.branch()))).append('\n');
        }
        return csv.toString();
    }

    /** 72's JSON, with the time_zone every period has given since. */
    private static String json72(List<Row> builds, int days, String zone) throws java.io.IOException {
        JSONArray arr = new JSONArray();
        for (Row b : builds) {
            JSONObject j = new JSONObject();
            j.put("job", b.job());
            j.put("build", b.build());
            j.put("timestamp", b.timestamp());
            j.put("duration_ms", b.durationMs());
            j.put("result", b.result());
            j.put("trigger", b.trigger() != null ? b.trigger() : JSONNull.getInstance());
            j.put("branch", b.branch() != null ? b.branch() : JSONNull.getInstance());
            arr.add(j);
        }
        JSONObject json = new JSONObject();
        json.put("period_days", days);
        json.put("time_zone", zone);
        json.put("total_builds", builds.size());
        json.put("builds", arr);
        StringWriter out = new StringWriter();
        json.write(out);
        return out.toString();
    }

    /**
     * Whether the settings and grants above show the user a recorded job. Admin is shown every job
     * the excluded pattern does not match and the default production pattern .* does. That leaves
     * out a name with a line terminator too. Alice is shown app.
     */
    private static boolean shown(String user, String job) {
        return switch (user) {
            case "admin" -> !job.matches("a,b|semi;colon") && job.matches(".*");
            case "alice" -> job.equals("app");
            default -> false;
        };
    }

    /**
     * What release 72 read for the user: the period, leaving out every recorded job the user is
     * not shown, its query kept as it shipped. It reads the file TestStores.at keeps the store in.
     */
    private List<Row> rows72(String user, long fromMs, long toMs) throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("metrics.db"))) {
            List<String> left = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT DISTINCT job_name FROM builds ORDER BY job_name")) {
                while (rs.next()) {
                    if (!shown(user, rs.getString("job_name"))) {
                        left.add(rs.getString("job_name"));
                    }
                }
            }
            String notIn = left.isEmpty() ? ""
                    : " AND job_name NOT IN (" + String.join(",", Collections.nCopies(left.size(), "?")) + ")";
            String sql = "SELECT * FROM builds WHERE timestamp BETWEEN ? AND ?" + notIn + " ORDER BY timestamp";
            List<Row> rows = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, fromMs);
                ps.setLong(2, toMs);
                for (int i = 0; i < left.size(); i++) {
                    ps.setString(3 + i, left.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(new Row(rs.getString("job_name"), rs.getInt("build_number"), rs.getLong("timestamp"),
                                rs.getLong("duration_ms"), rs.getString("result"), rs.getString("trigger_type"),
                                rs.getString("branch")));
                    }
                }
            }
            return rows;
        }
    }

    /** What this release reads for the user: the period in their scope, all at once. */
    private List<BuildRecord> buildsAs(String user, long fromMs, long toMs) {
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            return store.getAllBuilds(fromMs, toMs,
                    JobVisibility.scopeForCurrentUser(DoraGlobalConfiguration.get(), store));
        }
    }

    private static byte[] bytes(WebResponse response) throws Exception {
        try (InputStream in = response.getContentAsStream()) {
            return in.readAllBytes();
        }
    }

    @Test
    void everyUserGetsTheBytesTheWholeAnswerGave() throws Exception {
        assertEveryUserGetsTheBytesTheWholeAnswerGave();
    }

    @Test
    void theLastDaysGiveTheBytesTheWholeAnswerGave() throws Exception {
        assertTheLastDaysGiveTheBytesTheWholeAnswerGave();
    }

    /** Pages that end inside runs of builds sharing a start time give the same bytes. */
    @Test
    void readingAFewBuildsAtATimeGivesTheSameBytes() throws Exception {
        TestStores.pagedBy(store, 7);
        assertEveryUserGetsTheBytesTheWholeAnswerGave();
        assertTheLastDaysGiveTheBytesTheWholeAnswerGave();
    }

    private void assertEveryUserGetsTheBytesTheWholeAnswerGave() throws Exception {
        // the single build of the one-day period is at 01:00 UTC, so that period stays in UTC
        String[][] periods = {
                {"from=" + first + "&to=" + first.plusDays(39), first.toString(), first.plusDays(39).toString(),
                        "UTC"},
                {"from=" + first.plusDays(5) + "&to=" + first.plusDays(9), first.plusDays(5).toString(),
                        first.plusDays(9).toString(), "Asia/Kolkata"},
                {"from=" + first.plusDays(30) + "&to=" + first.plusDays(30), first.plusDays(30).toString(),
                        first.plusDays(30).toString(), "UTC"},
                {"from=" + first.plusDays(25) + "&to=" + first.plusDays(28), first.plusDays(25).toString(),
                        first.plusDays(28).toString(), "America/St_Johns"},
        };
        Map<String, Integer> sizes = new LinkedHashMap<>();
        for (String user : List.of("admin", "alice", "nobody")) {
            JenkinsRule.WebClient wc = j.createWebClient().login(user);
            for (int i = 0; i < periods.length; i++) {
                String[] p = periods[i];
                // the whole days from and to name, in the zone asked for
                LocalDate from = LocalDate.parse(p[1]);
                LocalDate to = LocalDate.parse(p[2]);
                ZoneId zone = ZoneId.of(p[3]);
                int days = (int) ChronoUnit.DAYS.between(from, to) + 1;
                List<Row> builds = rows72(user, from.atStartOfDay(zone).toInstant().toEpochMilli(),
                        to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1);
                sizes.put(user + " " + i, builds.size());
                String query = "dora-api/export?" + p[0] + "&tz=" + p[3];

                WebResponse csv = wc.goTo(query + "&format=csv", null).getWebResponse();
                assertEquals(200, csv.getStatusCode());
                assertEquals("text/csv;charset=UTF-8", csv.getResponseHeaderValue("Content-Type"));
                assertEquals("attachment; filename=dora-metrics-export.csv",
                        csv.getResponseHeaderValue("Content-Disposition"));
                assertArrayEquals(csv72(builds).getBytes(StandardCharsets.UTF_8), bytes(csv), user + " " + query);

                WebResponse json = wc.goTo(query, null).getWebResponse();
                assertEquals(200, json.getStatusCode());
                assertEquals("application/json;charset=utf-8", json.getResponseHeaderValue("Content-Type"));
                assertArrayEquals(json72(builds, days, p[3]).getBytes(StandardCharsets.UTF_8), bytes(json),
                        user + " " + query);
            }
        }
        // the views differ: alice reads part of what admin reads, nobody reads nothing
        assertTrue(sizes.get("alice 0") > 0 && sizes.get("alice 0") < sizes.get("admin 0"), sizes.toString());
        assertTrue(sizes.get("alice 1") > 0 && sizes.get("alice 1") < sizes.get("admin 1"), sizes.toString());
        assertEquals(1, sizes.get("alice 2"), sizes.toString());
        assertEquals(0, sizes.get("nobody 0"), sizes.toString());
        assertTrue(buildsAs("alice", 0, Long.MAX_VALUE).stream().allMatch(b -> b.jobName.equals("app")));

        JenkinsRule.WebClient stranger = j.createWebClient();
        stranger.setThrowExceptionOnFailingStatusCode(false);
        stranger.login("stranger");
        WebResponse refused = stranger.goTo("dora-api/export?format=csv&days=90", null).getWebResponse();
        assertEquals(403, refused.getStatusCode());
        assertFalse(refused.getContentAsString().contains("job_name,build_number"));
    }

    private void assertTheLastDaysGiveTheBytesTheWholeAnswerGave() throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login("admin");
        long now = System.currentTimeMillis();
        // every build is well inside the last 60 days, so the second the request is served at does not matter
        List<Row> builds = rows72("admin", now - 60 * 86_400_000L + 3_600_000L, now);
        assertTrue(builds.size() > 500, "builds: " + builds.size());
        assertArrayEquals(csv72(builds).getBytes(StandardCharsets.UTF_8),
                bytes(wc.goTo("dora-api/export?days=60&format=csv", null).getWebResponse()));
        assertArrayEquals(json72(builds, 60, ZoneId.systemDefault().getId()).getBytes(StandardCharsets.UTF_8),
                bytes(wc.goTo("dora-api/export?days=60", null).getWebResponse()));
    }
}
