package io.jenkins.plugins.dorametrics.ui;

import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.TaskListener;
import hudson.model.User;
import io.jenkins.plugins.dorametrics.store.DatabaseHealthMonitor;
import io.jenkins.plugins.dorametrics.store.MetricsMaintenanceTask;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.StoreHealth;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.store.TestStores;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.ToolResult;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.Transport;
import jenkins.model.Jenkins;
import jenkins.security.ApiTokenProperty;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * While the database cannot be read, every surface that reads it says so, for every user and
 * with nothing of the cause: the API answers 503, the MCP tools answer an error, and the
 * dashboard and the job tab show an alert and N/A. Nothing answers with zeros or an empty list.
 */
@WithJenkins
class UnreadableDatabaseTest {

    private static final long HOUR = 3_600_000L;
    private static final String UNAVAILABLE = new JSONObject().element("error", StoreUnavailableException.MESSAGE).toString();
    private static final String CLAUSE = "Fails with an error when the metrics database cannot be read.";
    private static final String[] TOOLS = {"getDoraOverview", "getDoraPipelineRankings", "getDoraStageRankings", "getDoraTrends"};
    private static final String[] LANGUAGES = {"en", "de", "fr", "es", "ja", "zh-CN", "pt-BR", "ru", "tr", "ko"};
    private static final String[] TABLES = {"rank-slowest", "rank-failing", "rank-improved", "rank-flakiest",
            "stage-slowest", "stage-failing"};

    private JenkinsRule j;
    private MetricsStore store;
    private Path db;
    private final Map<String, String> tokens = new HashMap<>();

    @TempDir
    Path tmp;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        db = store.getDatabaseFile().toPath();
        FreeStyleProject app = j.createFreeStyleProject("app");
        j.createFreeStyleProject("other");
        long now = System.currentTimeMillis();
        for (int i = 1; i <= 4; i++) {
            long id = store.insertBuild("app", i, now - (30 - i) * HOUR, 60_000L * i, i == 2 ? "FAILURE" : "SUCCESS", "SCM", "main");
            store.insertStage(id, "compile", 20_000L, "SUCCESS");
            store.insertCommit(id, "sha" + i, now - (31 - i) * HOUR);
            store.insertBuild("other", i, now - (20 - i) * HOUR, 30_000L, "SUCCESS", "SCM", "main");
        }
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(app).to("alice"));
        for (String user : new String[] {"admin", "alice"}) {
            tokens.put(user, User.getById(user, true).getProperty(ApiTokenProperty.class).generateNewToken("t").plainValue);
        }
    }

    private void moveAway() throws Exception {
        Files.move(db, db.resolveSibling("metrics.db.moved"));
    }

    private void moveBack() throws Exception {
        Files.move(db.resolveSibling("metrics.db.moved"), db);
    }

    /** A store opened on a file that is not a database at all. */
    private void damaged() throws Exception {
        Path file = tmp.resolve("metrics.db");
        byte[] noise = new byte[8192];
        new Random(42).nextBytes(noise);
        Files.write(file, noise);
        MetricsStore.setInstance(TestStores.at(tmp));
        db = file;
    }

    private JenkinsRule.WebClient as(String user, String language) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().withBasicCredentials(user, tokens.get(user));
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        if (language != null) {
            wc.addRequestHeader("Accept-Language", language);
        }
        return wc;
    }

    private List<String> apiPaths() {
        LocalDate today = LocalDate.now();
        String range = "from=" + today.minusDays(6) + "&to=" + today + "&tz=UTC";
        return List.of("dora-api/overview", "dora-api/overview?" + range, "dora-api/pipelines", "dora-api/pipelines?limit=3&" + range,
                "dora-api/stages", "dora-api/stages?days=7", "dora-api/trends", "dora-api/trends?job=app&days=7",
                "dora-api/export", "dora-api/export?format=csv", "dora-api/export?format=csv&" + range);
    }

    /**
     * What a non-administrator must never be shown: SQLite text, the file or a stack trace. A tool
     * error names the exception's class, as the MCP Server plugin words every tool error, and that
     * class is the plugin's own, so it is the one exception allowed.
     */
    private void assertNoDetail(String where, String body) {
        String lower = body.toLowerCase(Locale.ROOT).replace("storeunavailableexception: ", "");
        for (String detail : new String[] {"sqlite", "metrics.db", "notadb", "cantopen", "jdbc", "exception",
                "\tat ", "caused by", "stack trace"}) {
            assertFalse(lower.contains(detail), where + " shows " + detail + ":\n" + body);
        }
        assertFalse(body.contains(db.getParent().toString()), where + " shows the folder of the database");
    }

    /** Every card and every table of the page says N/A, under the alert. */
    private void assertNotAvailable(String where, HtmlPage page, String[] tables) {
        DomNode alert = page.querySelector("#dora-store-error");
        assertNotNull(alert, where + " has no alert:\n" + page.asXml());
        assertEquals("alert", ((DomElement) alert).getAttribute("role"), where);
        assertEquals(StoreUnavailableException.MESSAGE, alert.asNormalizedText(), where);
        List<String> cards = new ArrayList<>();
        page.querySelectorAll(".dora-card-value").forEach(n -> cards.add(n.asNormalizedText()));
        assertFalse(cards.isEmpty(), where);
        assertTrue(cards.stream().allMatch("N/A"::equals), where + " cards " + cards);
        page.querySelectorAll(".dora-card-band").forEach(n -> assertEquals("N/A", n.asNormalizedText(), where));
        for (String table : tables) {
            DomNode body = table == null ? page.querySelector(".job-dora tbody") : page.querySelector("#" + table);
            assertNotNull(body, where + " " + table);
            assertEquals(1, body.querySelectorAll("tr").size(), where + " " + table);
            assertEquals("N/A", body.asNormalizedText(), where + " " + table);
        }
    }

    private void everySurfaceSaysItCannotRead(String why) throws Exception {
        for (String user : new String[] {"alice", "admin"}) {
            JenkinsRule.WebClient wc = as(user, null);
            for (String path : apiPaths()) {
                Page page = wc.goTo(path, null);
                String where = why + " " + user + " " + path;
                assertEquals(503, page.getWebResponse().getStatusCode(), where);
                assertTrue(page.getWebResponse().getContentType().startsWith("application/json"), where);
                assertEquals(UNAVAILABLE, page.getWebResponse().getContentAsString(), where);
            }
            for (String language : user.equals("alice") ? LANGUAGES : new String[] {null}) {
                JenkinsRule.WebClient localized = as(user, language);
                String where = why + " " + user + " " + language;
                HtmlPage dashboard = localized.goTo("dora-metrics/");
                assertEquals(200, dashboard.getWebResponse().getStatusCode(), where);
                assertNotAvailable(where + " dashboard", dashboard, TABLES);
                HtmlPage tab = localized.goTo("job/app/dora-metrics/");
                assertEquals(200, tab.getWebResponse().getStatusCode(), where);
                assertNotAvailable(where + " job tab", tab, new String[] {null});
                if (user.equals("alice")) {
                    assertNoDetail(where + " dashboard", dashboard.getWebResponse().getContentAsString());
                    assertNoDetail(where + " job tab", tab.getWebResponse().getContentAsString());
                }
            }
            for (Transport transport : Transport.values()) {
                try (McpTestClient mcp = McpTestClient.open(transport, j.getURL(), user, tokens.get(user))) {
                    for (String tool : TOOLS) {
                        for (JSONObject args : new JSONObject[] {new JSONObject(), new JSONObject().element("days", 7),
                                tool.equals("getDoraTrends") ? new JSONObject().element("job", "app") : new JSONObject()}) {
                            ToolResult result = mcp.call(tool, args);
                            String where = why + " " + user + " " + transport + " " + tool + " " + args;
                            assertTrue(result.isError(), where + ": " + result.text());
                            assertTrue(result.text().contains(StoreUnavailableException.MESSAGE), where + ": " + result.text());
                            assertNoDetail(where, result.text());
                        }
                    }
                }
            }
        }
        JSONObject status = JSONObject.fromObject(as("admin", null).goTo("dora-api/importStatus", null)
                .getWebResponse().getContentAsString());
        assertFalse(status.getJSONObject("database").getBoolean("readable"), why + " " + status);
    }

    @Test
    void aMissingDatabaseIsNeverShownAsZeros() throws Exception {
        moveAway();
        everySurfaceSaysItCannotRead("missing");
    }

    @Test
    void aDamagedDatabaseIsNeverShownAsZeros() throws Exception {
        damaged();
        everySurfaceSaysItCannotRead("damaged");
    }

    private int failedReads() {
        StoreHealth.Outage outage = MetricsStore.getInstance().health().readOutage();
        return outage == null ? 0 : outage.failures;
    }

    @Test
    void aPageTriesOneReadAndNoMore() throws Exception {
        moveAway();
        JenkinsRule.WebClient wc = as("alice", null);
        for (String path : new String[] {"dora-metrics/", "job/app/dora-metrics/", "dora-metrics/", "job/app/dora-metrics/"}) {
            int before = failedReads();
            wc.goTo(path);
            assertEquals(before + 1, failedReads(), path);
        }
    }

    @Test
    void whileTheDatabaseCanBeReadNothingSaysOtherwise() throws Exception {
        for (String user : new String[] {"alice", "admin"}) {
            JenkinsRule.WebClient wc = as(user, null);
            for (String path : new String[] {"dora-metrics/", "job/app/dora-metrics/"}) {
                HtmlPage page = wc.goTo(path);
                String body = page.getWebResponse().getContentAsString();
                assertNull(page.querySelector("#dora-store-error"), user + " " + path);
                assertFalse(body.contains(StoreUnavailableException.MESSAGE), user + " " + path);
                assertNoDetail(user + " " + path, body);
            }
            for (String path : apiPaths()) {
                assertEquals(200, wc.goTo(path, null).getWebResponse().getStatusCode(), user + " " + path);
            }
        }
        assertNull(MetricsStore.getInstance().health().readOutage());
    }

    @Test
    void theDetectorFindsTheDetailWhereItIsShown() throws Exception {
        moveAway();
        assertEquals(503, as("alice", null).goTo("dora-api/overview", null).getWebResponse().getStatusCode());
        DatabaseHealthMonitor monitor = ExtensionList.lookupSingleton(DatabaseHealthMonitor.class);
        // the administrator's alert names the file and the error, so the check above would catch them
        String shown = monitor.getDatabasePath() + " " + monitor.getError();
        assertTrue(shown.contains(db.getParent().toString()) && shown.contains("metrics.db is missing"), shown);
        assertThrows(AssertionError.class, () -> assertNoDetail("the alert", shown));
    }

    /** One run of the hourly maintenance, as Jenkins runs it. */
    private static void maintenance() throws Exception {
        Method execute = MetricsMaintenanceTask.class.getDeclaredMethod("execute", TaskListener.class);
        execute.setAccessible(true);
        execute.invoke(ExtensionList.lookupSingleton(MetricsMaintenanceTask.class), TaskListener.NULL);
    }

    @Test
    void theAdministratorAlertFollowsTheReads() throws Exception {
        DatabaseHealthMonitor monitor = ExtensionList.lookupSingleton(DatabaseHealthMonitor.class);
        JenkinsRule.WebClient wc = as("alice", null);
        assertEquals(200, wc.goTo("dora-api/overview", null).getWebResponse().getStatusCode());
        assertFalse(monitor.isActivated(), "healthy");

        moveAway();
        assertEquals(503, wc.goTo("dora-api/overview", null).getWebResponse().getStatusCode());
        assertTrue(monitor.isActivated() && monitor.isFailing(), "a failed read turns it on");
        assertEquals("read", monitor.getFailure());

        moveBack();
        assertEquals(200, wc.goTo("dora-api/overview", null).getWebResponse().getStatusCode());
        assertFalse(monitor.isActivated(), "a read that works turns it off");

        moveAway();
        wc.goTo("job/app/dora-metrics/");
        assertTrue(monitor.isActivated(), "a page that could not read turns it on");
        maintenance();
        assertTrue(monitor.isFailing(), "still failing after the hourly check");

        moveBack();
        assertTrue(monitor.isFailing(), "nothing has read since");
        maintenance();
        assertNull(MetricsStore.getInstance().health().readOutage(), "the hourly check read it");
        assertFalse(monitor.isActivated(), "the hourly check turns it off without anyone reading");
    }

    @Test
    void aFigureThatFailsForAnotherReasonShowsNoTrace() throws Exception {
        String detail = "figure-detail-" + tmp;
        MetricsStore.setInstance(TestStores.withFailingJobReads(tmp, detail));
        for (String user : new String[] {"alice", "admin"}) {
            Page page = as(user, null).goTo("job/app/dora-metrics/", null);
            String body = page.getWebResponse().getContentAsString();
            assertFalse(body.contains(detail), user + ":\n" + body);
            assertFalse(body.contains("IllegalStateException") || body.contains("\tat "), user + ":\n" + body);
        }
    }

    @Test
    void everyToolSaysItCanFailWhenTheDatabaseCannotBeRead() throws Exception {
        try (McpTestClient mcp = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "alice", tokens.get("alice"))) {
            JSONArray listed = mcp.listTools().getJSONArray("tools");
            int found = 0;
            for (int i = 0; i < listed.size(); i++) {
                JSONObject tool = listed.getJSONObject(i);
                if (List.of(TOOLS).contains(tool.getString("name"))) {
                    assertTrue(tool.getString("description").contains(CLAUSE), tool.getString("name"));
                    found++;
                }
            }
            assertEquals(TOOLS.length, found);
        }
    }
}
