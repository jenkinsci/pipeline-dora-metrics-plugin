package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Show Deleted Pipelines in Rankings. old-app was deleted, created again and deleted again, so
 * its history is kept under two detached names. ghost-app has builds but no job and no marker,
 * and skip-app was deleted but the job filters leave it out by its name from before the delete.
 * admin may do anything, alice has Overall/Read and may read only open-app.
 */
@WithJenkins
class DeletedPipelinesInRankingsTest {

    private static final long DAY = 86_400_000L;
    private static final String MARKER = MetricsStore.DELETED_MARKER;
    private static final String[] RANKINGS = {"slowest", "most_failing", "flakiest", "most_improved"};
    private static final String[] TABLES = {"rank-slowest", "rank-failing", "rank-flakiest", "rank-improved"};
    private static final DateTimeFormatter UTC_MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private JenkinsRule j;
    private MetricsStore store;
    private DoraGlobalConfiguration config;
    /** The admin's rankings before old-app was deleted. */
    private JSONObject whileItExisted;
    /** The detached names of old-app, the first deletion first. */
    private final List<String> detached = new ArrayList<>();

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        config = DoraGlobalConfiguration.get();
        // the exact name, so only a filter that judges the kept history by its original name leaves it out
        config.setExcludedJobPattern("skip-app");
        long now = System.currentTimeMillis();

        FreeStyleProject open = j.createFreeStyleProject("open-app");
        for (int i = 1; i <= 3; i++) {
            store.insertBuild("open-app", i, now - i * DAY, 60_000L, "SUCCESS", "SCM", "main");
        }
        // slow in the 30 days before the period, then faster and flipping between results in it
        FreeStyleProject old = j.createFreeStyleProject("old-app");
        store.insertBuild("old-app", 1, now - 45 * DAY, 600_000L, "SUCCESS", "SCM", "feature");
        store.insertBuild("old-app", 2, now - 40 * DAY, 600_000L, "FAILURE", "SCM", "feature");
        for (int i = 3; i <= 6; i++) {
            store.insertBuild("old-app", i, now - (10 - i) * DAY, 120_000L, i % 2 == 0 ? "FAILURE" : "SUCCESS", "SCM", "feature");
        }
        FreeStyleProject skip = j.createFreeStyleProject("skip-app");
        store.insertBuild("skip-app", 1, now - DAY, 900_000L, "FAILURE", "SCM", "main");
        store.insertBuild("ghost-app", 1, now - DAY, 900_000L, "FAILURE", "SCM", "main");

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(open).to("alice"));

        whileItExisted = pipelines("admin");

        old.delete();
        // the marker carries the time of the delete, so the second one needs a later millisecond
        long first = System.currentTimeMillis();
        while (System.currentTimeMillis() == first) {
            Thread.onSpinWait();
        }
        FreeStyleProject again = j.createFreeStyleProject("old-app");
        store.insertBuild("old-app", 1, now - DAY, 300_000L, "SUCCESS", "SCM", "feature");
        again.delete();
        skip.delete();

        for (String name : store.getAllJobNames()) {
            if (name.startsWith("old-app" + MARKER)) {
                detached.add(name);
            }
        }
        Collections.sort(detached);
        assertEquals(2, detached.size(), "each delete keeps its own history: " + store.getAllJobNames());
    }

    private String get(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        wc.login(user);
        Page page = wc.goTo(path, null);
        assertEquals(200, page.getWebResponse().getStatusCode(), path);
        return page.getWebResponse().getContentAsString();
    }

    private JSONObject pipelines(String user) throws Exception {
        return JSONObject.fromObject(get(user, "dora-api/pipelines?days=30"));
    }

    private HtmlPage dashboard(String user) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        wc.login(user);
        return wc.goTo("dora-metrics/");
    }

    /** The four ranking tables as rendered with the page. */
    private String rankingTables(String user) throws Exception {
        HtmlPage page = dashboard(user);
        StringBuilder tables = new StringBuilder();
        for (String table : TABLES) {
            tables.append(page.getElementById(table).asXml());
        }
        return tables.toString();
    }

    private static JSONObject row(JSONArray rows, String job) {
        for (int i = 0; i < rows.size(); i++) {
            if (job.equals(rows.getJSONObject(i).getString("job"))) {
                return rows.getJSONObject(i);
            }
        }
        return null;
    }

    private static long deletedAt(String detachedName) {
        return Long.parseLong(detachedName.substring(detachedName.indexOf(MARKER) + MARKER.length()));
    }

    private static int totalBuilds(JSONObject trends) {
        JSONArray points = trends.getJSONArray("trends");
        int total = 0;
        for (int i = 0; i < points.size(); i++) {
            total += points.getJSONObject(i).getInt("total_builds");
        }
        return total;
    }

    @Test
    void offByDefaultNobodySeesDeletedJobsInTheRankings() throws Exception {
        assertFalse(config.isShowDeletedPipelinesInRankings());
        for (String user : new String[] {"admin", "alice"}) {
            String rest = get(user, "dora-api/pipelines?days=30");
            assertFalse(rest.contains("old-app") || rest.contains("deleted"), user + ": " + rest);
            assertTrue(rest.contains("open-app"), user + ": " + rest);
            String tables = rankingTables(user);
            assertFalse(tables.contains("old-app") || tables.contains("dora-deleted"), user + ": " + tables);
        }
    }

    @Test
    void anAdministratorSeesDeletedJobsMarkedAndNotLinked() throws Exception {
        config.setShowDeletedPipelinesInRankings(true);
        JSONObject rest = pipelines("admin");
        for (String ranking : new String[] {"slowest", "most_failing"}) {
            for (String name : detached) {
                assertNotNull(row(rest.getJSONArray(ranking), name), ranking + " lists " + name + ": " + rest);
            }
        }
        for (String ranking : RANKINGS) {
            JSONArray rows = rest.getJSONArray(ranking);
            for (int i = 0; i < rows.size(); i++) {
                JSONObject row = rows.getJSONObject(i);
                String job = row.getString("job");
                if (job.contains(MARKER)) {
                    assertTrue(row.getBoolean("deleted"), row.toString());
                    assertEquals(deletedAt(job), row.getLong("deleted_at"), row.toString());
                } else {
                    assertFalse(row.has("deleted") || row.has("deleted_at"), "a live job is not marked: " + row);
                }
            }
        }

        HtmlPage page = dashboard("admin");
        for (String table : TABLES) {
            for (HtmlElement link : page.getElementById(table).getElementsByTagName("a")) {
                assertFalse(link.getAttribute("href").contains("old-app"), table + ": " + link.asXml());
            }
        }
        DomElement slowest = page.getElementById("rank-slowest");
        assertTrue(slowest.asXml().contains("job/open-app/dora-metrics/"), "a live job keeps its link: " + slowest.asXml());
        for (String name : detached) {
            // the name without the marker, the recorded name on hover, and when it was deleted
            DomElement label = slowest.getFirstByXPath(".//span[@title='" + name + "']");
            assertNotNull(label, name + " in " + slowest.asXml());
            assertEquals("old-app", label.getTextContent());
            DomElement tag = label.getNextElementSibling();
            assertEquals("dora-deleted", tag.getAttribute("class"), slowest.asXml());
            assertEquals(String.valueOf(deletedAt(name)), tag.getAttribute("data-deleted-at"));
            // without the script the tag gives the time in UTC, and the script shows it in the viewer's zone
            String expectedTag = "deleted " + UTC_MINUTE.format(Instant.ofEpochMilli(deletedAt(name))) + " UTC";
            assertEquals(expectedTag, tag.getTextContent());
            // a real space between name and tag, so they are read and copied as two words
            DomNode cell = label.getParentNode();
            assertEquals("old-app " + expectedTag, cell.getTextContent(), cell.asXml());
        }
    }

    @Test
    void aReaderNeverSeesDeletedJobs() throws Exception {
        config.setShowDeletedPipelinesInRankings(true);
        String rest = get("alice", "dora-api/pipelines?days=30");
        assertFalse(rest.contains("old-app") || rest.contains("deleted"), rest);
        assertTrue(rest.contains("open-app"), rest);
        String tables = rankingTables("alice");
        assertFalse(tables.contains("old-app") || tables.contains("dora-deleted"), tables);
    }

    @Test
    void theJobNameOfADeletedRowWorksInTrends() throws Exception {
        config.setShowDeletedPipelinesInRankings(true);
        JSONArray slowest = pipelines("admin").getJSONArray("slowest");
        int checked = 0;
        for (int i = 0; i < slowest.size(); i++) {
            JSONObject row = slowest.getJSONObject(i);
            if (!row.optBoolean("deleted")) {
                continue;
            }
            String job = row.getString("job");
            JSONObject trends = JSONObject.fromObject(
                    get("admin", "dora-api/trends?days=30&job=" + URLEncoder.encode(job, StandardCharsets.UTF_8)));
            assertEquals(job, trends.getString("job"));
            assertEquals(row.getInt("build_count"), totalBuilds(trends), job);
            checked++;
        }
        assertEquals(2, checked, slowest.toString());
    }

    @Test
    void mostImprovedAndFlakiestRankADeletedJobAsTheyDidWhileItExisted() throws Exception {
        config.setShowDeletedPipelinesInRankings(true);
        JSONObject afterDelete = pipelines("admin");
        for (String ranking : RANKINGS) {
            JSONObject before = row(whileItExisted.getJSONArray(ranking), "old-app");
            JSONObject after = row(afterDelete.getJSONArray(ranking), detached.get(0));
            assertNotNull(before, ranking + " while it existed: " + whileItExisted);
            assertNotNull(after, ranking + " after the delete: " + afterDelete);
            assertEquals(before.getString("value"), after.getString("value"), ranking);
            assertEquals(before.getInt("build_count"), after.getInt("build_count"), ranking);
        }
    }

    @Test
    void onlyHistoryMarkedAsDeletedIsShownAndTheJobFiltersStillApply() throws Exception {
        config.setShowDeletedPipelinesInRankings(true);
        config.setIgnoreDisabledPipelines(true);
        String rest = get("admin", "dora-api/pipelines?days=30");
        assertFalse(rest.contains("ghost-app"), "builds of a job that is only missing: " + rest);
        assertFalse(rest.contains("skip-app"), "a deleted job the job filters leave out: " + rest);
        assertTrue(rest.contains(detached.get(0)), "a deleted job is not a disabled one: " + rest);
        String tables = rankingTables("admin");
        assertFalse(tables.contains("ghost-app") || tables.contains("skip-app"), tables);
    }

    @Test
    void theRankingFilterChecksForAdministerItself() {
        // alice's rankings never hold a deleted job's history to begin with, so ask the filter directly,
        // the one the REST and MCP answers and the dashboard's first render all use
        config.setShowDeletedPipelinesInRankings(true);
        String name = detached.get(0);
        List<RankedPipeline> rows = List.of(new RankedPipeline("open-app", 1, "1s", 1),
                new RankedPipeline(name, 1, "1s", 1), new RankedPipeline("ghost-app", 1, "1s", 1));
        try (ACLContext ignored = ACL.as2(User.getById("alice", true).impersonate2())) {
            assertEquals(List.of("open-app"), shown(rows));
        }
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            assertEquals(List.of("open-app", name + " marked deleted"), shown(rows));
            config.setShowDeletedPipelinesInRankings(false);
            assertEquals(List.of("open-app"), shown(rows));
        }
    }

    private List<String> shown(List<RankedPipeline> rows) {
        return DoraApiAction.filterVisible(rows, j.jenkins).stream()
                .map(r -> r.isDeleted() ? r.jobName + " marked deleted" : r.jobName)
                .collect(Collectors.toList());
    }

    /**
     * A live job whose name holds the marker is still a live job. Jenkins refuses '@' in a name
     * typed by a user, but a multibranch project names a branch job after the branch and leaves
     * '@' alone, so a branch keep@deleted-1600000000000 gives exactly this job. A rename makes it
     * here, since a rename does not run that name check either.
     */
    @Test
    void aLiveJobWhoseNameHoldsTheMarkerIsAPlainLinkedRow() throws Exception {
        FreeStyleProject live = j.createFreeStyleProject("keep");
        String name = "keep" + MARKER + "1600000000000";
        live.renameTo(name);
        assertNotNull(j.jenkins.getItemByFullName(name));
        long now = System.currentTimeMillis();
        for (int i = 1; i <= 3; i++) {
            store.insertBuild(name, i, now - i * DAY, 1_200_000L, i == 2 ? "FAILURE" : "SUCCESS", "SCM", "main");
        }
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(j.jenkins.getItemByFullName("open-app"), live).to("alice"));

        assertLiveAndLinked("alice", name);
        config.setShowDeletedPipelinesInRankings(true);
        assertLiveAndLinked("admin", name);
        // the setting is on for this answer, so the kept history of old-app is there and marked
        assertTrue(row(pipelines("admin").getJSONArray("slowest"), detached.get(0)).getBoolean("deleted"));
    }

    private void assertLiveAndLinked(String user, String name) throws Exception {
        JSONObject rest = pipelines(user);
        for (String ranking : new String[] {"slowest", "most_failing", "flakiest"}) {
            JSONObject row = row(rest.getJSONArray(ranking), name);
            assertNotNull(row, user + " " + ranking + ": " + rest);
            assertFalse(row.has("deleted") || row.has("deleted_at"), user + " " + ranking + ": " + row);
        }
        HtmlPage page = dashboard(user);
        for (String table : new String[] {"rank-slowest", "rank-failing", "rank-flakiest"}) {
            DomElement tbody = page.getElementById(table);
            List<HtmlElement> links = new ArrayList<>();
            for (HtmlElement link : tbody.getElementsByTagName("a")) {
                if (name.equals(link.getTextContent())) {
                    links.add(link);
                }
            }
            assertEquals(1, links.size(), user + " " + table + ": " + tbody.asXml());
            HtmlElement link = links.get(0);
            assertTrue(link.getAttribute("href").endsWith("/dora-metrics/"), link.asXml());
            // the link is all the cell holds, with no tag and no name cut at the marker
            DomNode cell = link.getParentNode();
            assertEquals(1, cell.getChildNodes().size(), cell.asXml());
            assertEquals(name, cell.getTextContent(), cell.asXml());
        }
    }

    /** Names a branch or a pipeline author can choose, in a deleted job's row. Nothing in them may become markup. */
    @Test
    void hostileNamesAreEscapedInThePageAndInTheJson() throws Exception {
        String[] names = {
            "q\"onmouseover=\"alert(1)" + MARKER + "1700000000000",
            "<img src=x onerror=alert(2)>" + MARKER + "1700000000000",
            "a'onfocus='alert(3)&amp;</td></tr><script>alert(4)</script>" + MARKER + "1700000000000",
        };
        long now = System.currentTimeMillis();
        for (String n : names) {
            for (int i = 1; i <= 3; i++) {
                store.insertBuild(n, i, now - i * DAY, 1_500_000L, "SUCCESS", "SCM", "main");
            }
        }
        config.setShowDeletedPipelinesInRankings(true);

        // the JSON gives each name back as exactly the same string, in a row marked deleted
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        wc.login("admin");
        Page answer = wc.goTo("dora-api/pipelines?days=30", null);
        assertEquals("application/json", answer.getWebResponse().getContentType());
        JSONArray slowest = JSONObject.fromObject(answer.getWebResponse().getContentAsString()).getJSONArray("slowest");
        for (String n : names) {
            JSONObject r = row(slowest, n);
            assertNotNull(r, n + " in " + slowest);
            assertTrue(r.getBoolean("deleted"), r.toString());
        }

        // the page shows every name as text, with no element or attribute any of them tried to add
        HtmlPage page = dashboard("admin");
        List<String> problems = new ArrayList<>();
        for (String table : TABLES) {
            for (DomElement e : page.getElementById(table).getDomElementDescendants()) {
                if (!List.of("tr", "td", "a", "span").contains(e.getTagName())) {
                    problems.add(table + ": <" + e.getTagName() + ">");
                }
                for (String attr : e.getAttributesMap().keySet()) {
                    if (attr.startsWith("on")) {
                        problems.add(table + ": <" + e.getTagName() + " " + attr + ">");
                    }
                }
            }
        }
        assertEquals(List.of(), problems);
        DomElement slowestTable = page.getElementById("rank-slowest");
        for (String n : names) {
            DomElement label = null;
            for (HtmlElement span : slowestTable.getElementsByTagName("span")) {
                if (n.equals(span.getAttribute("title"))) {
                    label = span;
                }
            }
            assertNotNull(label, n + " in " + slowestTable.asXml());
            assertEquals(n.substring(0, n.indexOf(MARKER)), label.getTextContent());
        }
    }
}
