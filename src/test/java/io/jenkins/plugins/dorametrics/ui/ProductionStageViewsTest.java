package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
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
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the dashboard, the job tab, the REST API and the MCP tools say about where deployments
 * come from, and how they behave in stage mode with nothing stored, with a database that cannot be
 * read, with a pattern that matches nothing yet and with one that is not a regex.
 */
@WithJenkins
class ProductionStageViewsTest {

    private static final long HOUR = 3_600_000L;
    private static final String DEFAULT_PATTERN = "(?i).*deploy.*prod.*";
    private static final String LINE = "Deployments: builds that ran a stage matching ";
    private static final String LINE_END = ". A job that never recorded a stage counts when its name matches.";
    private static final String NO_DEPLOYMENT = "No production deployment in this period";
    private static final String BUILD_RATE = "Build Failure Rate: ";

    private JenkinsRule j;
    private MetricsStore store;
    private final Map<String, String> tokens = new HashMap<>();

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        for (String job : new String[] {"app-deploy", "app-deploy-fails", "app-smoke-fails", "app-pr-skip", "app-scripted", "idle"}) {
            j.createFreeStyleProject(job);
        }
    }

    private static void settings(Object... pairs) throws Exception {
        JSONObject json = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            json.put((String) pairs[i], pairs[i + 1]);
        }
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, json);
    }

    private static void stageMode(String pattern) throws Exception {
        settings("deploymentsFromProductionStage", true, "productionStagePattern", pattern);
    }

    private JenkinsRule.WebClient browser() {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc;
    }

    /** The dashboard once every stage name is checked against the pattern in use. */
    private HtmlPage dashboard() throws Exception {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        return dashboardNow();
    }

    /** The dashboard as it is now. */
    private HtmlPage dashboardNow() throws Exception {
        HtmlPage page = browser().goTo("dora-metrics/");
        assertEquals(200, page.getWebResponse().getStatusCode(), page.getWebResponse().getContentAsString());
        return page;
    }

    /** A job's tab once every stage name is checked against the pattern in use. */
    private HtmlPage tab(String job) throws Exception {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        return tabNow(job);
    }

    /** A job's tab as it is now. */
    private HtmlPage tabNow(String job) throws Exception {
        HtmlPage page = browser().goTo("job/" + job + "/dora-metrics/");
        assertEquals(200, page.getWebResponse().getStatusCode(), page.getWebResponse().getContentAsString());
        return page;
    }

    /** The value on the Deployment Frequency card of a page. */
    private static String frequencyCard(HtmlPage page) {
        DomNode card = page.getFirstByXPath("//div[@class='jenkins-card'][div[@class='jenkins-card__title' and "
                + "normalize-space()='Deployment Frequency']]");
        assertNotNull(card, page.asXml());
        return ((DomNode) card.querySelector(".dora-card-value")).asNormalizedText();
    }

    private static DomElement line(HtmlPage page) {
        return page.getElementById("dora-deployments-from");
    }

    private static DomElement note(HtmlPage page) {
        return page.getElementById("dora-no-deployment");
    }

    private static String lineText(HtmlPage page) {
        DomElement line = line(page);
        assertNotNull(line, "the dashboard says what counts as a deployment: " + page.asXml());
        return line.asNormalizedText();
    }

    private static String noteText(HtmlPage page) {
        DomElement note = note(page);
        assertNotNull(note, "the tab says why there is no frequency: " + page.asXml());
        return note.asNormalizedText();
    }

    private static DomElement buildRate(HtmlPage page) {
        return page.getElementById("dora-build-failure-rate");
    }

    private static String buildRateText(HtmlPage page) {
        DomElement line = buildRate(page);
        assertNotNull(line, "the dashboard still shows the build failure rate: " + page.asXml());
        return line.asNormalizedText();
    }

    /** The overview of the last day once every stage name is checked against the pattern in use. */
    private JSONObject overview(JenkinsRule.WebClient wc) throws Exception {
        ProbeBuilds.classifyNow(MetricsStore.getInstance());
        return overviewNow(wc);
    }

    /** The overview of the last day as it is now. */
    private JSONObject overviewNow(JenkinsRule.WebClient wc) throws Exception {
        Page page = wc.goTo("dora-api/overview?days=1", null);
        assertEquals(200, page.getWebResponse().getStatusCode(), page.getWebResponse().getContentAsString());
        return JSONObject.fromObject(page.getWebResponse().getContentAsString());
    }

    private void users(Item... readable) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(readable).to("alice"));
        for (String user : new String[] {"admin", "alice"}) {
            tokens.put(user, User.getById(user, true).getProperty(ApiTokenProperty.class).generateNewToken("t").plainValue);
        }
    }

    private JenkinsRule.WebClient as(String user) {
        return browser().withBasicCredentials(user, tokens.get(user));
    }

    private static JSONObject args(Object... pairs) {
        JSONObject args = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            args.element((String) pairs[i], pairs[i + 1]);
        }
        return args;
    }

    @Test
    void theDashboardSaysWhatCountsAsADeploymentOnlyInStageMode() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        assertNull(line(dashboard()), "every build counts, as it always has");

        stageMode(DEFAULT_PATTERN);
        HtmlPage page = dashboard();
        assertEquals(LINE + DEFAULT_PATTERN + LINE_END, lineText(page));
        DomElement line = line(page);
        assertNull(line.querySelector("details"), "a custom pattern stays visible");
        DomElement cards = page.querySelector("[data-dora-part=cards]");
        assertEquals(line, cards.getNextElementSibling(), "the line sits under the cards");
    }

    @Test
    void theDashboardEscapesThePattern() throws Exception {
        String pattern = "<script>alert(1)</script>|(?i).*deploy.*prod.*";
        stageMode(pattern);

        HtmlPage page = dashboard();
        String html = page.getWebResponse().getContentAsString();
        assertFalse(html.contains("<script>alert(1)"), "the pattern is escaped");
        assertTrue(html.contains("<code>&lt;script>alert(1)&lt;/script>|(?i).*deploy.*prod.*</code>"), html);
        assertEquals(LINE + pattern + LINE_END, lineText(page));
    }

    @Test
    void theJobTabSaysNoProductionDeploymentInThisPeriodForAJobWithoutOne() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        HtmlPage skipped = tab("app-pr-skip");
        assertEquals("2.0/month", frequencyCard(skipped), "every green build counts, as it always has");
        assertNull(note(skipped));

        stageMode(DEFAULT_PATTERN);
        skipped = tab("app-pr-skip");
        assertEquals("N/A", frequencyCard(skipped));
        assertEquals(NO_DEPLOYMENT, noteText(skipped));

        HtmlPage deploys = tab("app-deploy");
        assertEquals("3.0/month", frequencyCard(deploys));
        assertNull(note(deploys));
        HtmlPage fails = tab("app-deploy-fails");
        assertEquals("0.0/day", frequencyCard(fails), "a deploy stage ran, and failed");
        assertNull(note(fails));
    }

    @Test
    void anEmptyStoreInStageModeShowsNotAvailableAndSaysWhy() throws Exception {
        stageMode(DEFAULT_PATTERN);

        HtmlPage page = dashboard();
        assertEquals("N/A", page.getElementById("kpi-df-value").asNormalizedText());
        assertEquals(LINE + DEFAULT_PATTERN + LINE_END, lineText(page));
        HtmlPage idle = tab("idle");
        assertEquals("N/A", frequencyCard(idle));
        assertEquals(NO_DEPLOYMENT, noteText(idle));

        JSONObject overview = overview(browser());
        assertEquals("production_stage", overview.getString("deployments_from"));
        assertEquals("N/A", overview.getJSONObject("deployment_frequency").getString("value"));
        assertTrue(overview.getJSONObject("deployment_frequency").get("raw_value") instanceof net.sf.json.JSONNull);
    }

    @Test
    void aDatabaseThatCannotBeReadInStageModeSaysSoAndNothingElse() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        users(j.jenkins.getItem("app-deploy"));
        stageMode(DEFAULT_PATTERN);
        ProbeBuilds.classifyNow(store);
        Path db = store.getDatabaseFile().toPath();
        Files.move(db, db.resolveSibling("metrics.db.moved"));
        try {
            HtmlPage page = browser().login("admin").goTo("dora-metrics/");
            assertNotNull(page.getElementById("dora-store-error"), page.asXml());
            assertEquals("N/A", page.getElementById("kpi-df-value").asNormalizedText());
            assertEquals(LINE + DEFAULT_PATTERN + LINE_END, lineText(page), "the setting is no data");

            HtmlPage tab = browser().login("admin").goTo("job/app-deploy/dora-metrics/");
            assertNotNull(tab.getElementById("dora-store-error"), tab.asXml());
            assertNull(note(tab), "the alert says why, not that nothing deployed");

            Page api = as("alice").goTo("dora-api/overview?days=1", null);
            assertEquals(503, api.getWebResponse().getStatusCode());
            assertEquals(new JSONObject().element("error", StoreUnavailableException.MESSAGE).toString(),
                    api.getWebResponse().getContentAsString());
            try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "alice", tokens.get("alice"))) {
                ToolResult result = client.call("getDoraOverview", args("days", 1));
                assertTrue(result.isError(), result.text());
                assertTrue(result.text().contains(StoreUnavailableException.MESSAGE), result.text());
            }
        } finally {
            Files.move(db.resolveSibling("metrics.db.moved"), db);
        }
    }

    @Test
    void aPatternThatMatchesNothingYetLeavesEveryDeployingJobAtNotAvailable() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        stageMode("Release to production");

        HtmlPage page = dashboard();
        assertEquals("N/A", page.getElementById("kpi-df-value").asNormalizedText());
        assertEquals(LINE + "Release to production" + LINE_END, lineText(page));
        HtmlPage deploys = tab("app-deploy");
        assertEquals("N/A", frequencyCard(deploys));
        assertEquals(NO_DEPLOYMENT, noteText(deploys));
    }

    @Test
    void theOverviewSaysWhereDeploymentsComeFromInTheApiAndTheTool() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        users(j.jenkins.getItem("app-deploy"));

        for (boolean everyBuild : new boolean[] {true, false}) {
            settings("deploymentsFromProductionStage", !everyBuild, "productionStagePattern", DEFAULT_PATTERN);
            String expected = everyBuild ? "every_build" : "production_stage";
            for (String user : new String[] {"admin", "alice"}) {
                JSONObject rest = overview(as(user));
                assertEquals(expected, rest.optString("deployments_from", "missing"), user);
                for (Transport transport : Transport.values()) {
                    try (McpTestClient client = McpTestClient.open(transport, j.getURL(), user, tokens.get(user))) {
                        ToolResult result = client.call("getDoraOverview", args("days", 1));
                        assertFalse(result.isError(), result.text());
                        assertEquals(rest.toString(), result.data().toString(), transport + " " + user);
                    }
                }
            }
        }
    }

    @Test
    void aReaderCountsOnlyTheJobsSheMayReadInStageMode() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        users(j.jenkins.getItem("app-deploy"), j.jenkins.getItem("app-pr-skip"));

        assertEquals("5.0/day", overview(as("alice")).getJSONObject("deployment_frequency").getString("value"));
        stageMode(DEFAULT_PATTERN);
        assertEquals("3.0/day", overview(as("alice")).getJSONObject("deployment_frequency").getString("value"),
                "app-deploy's three, and nothing of the jobs she may not read");
        assertEquals("5.0/day", overview(as("admin")).getJSONObject("deployment_frequency").getString("value"));
        ProbeBuilds.classifyNow(store);
        try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "alice", tokens.get("alice"))) {
            assertEquals("3.0/day", client.call("getDoraOverview", args("days", 1)).data()
                    .getJSONObject("deployment_frequency").getString("value"));
        }
    }

    @Test
    void aPatternThatIsNotARegexLeavesTheDashboardTheApiAndTheToolsWorking(@TempDir Path dir) throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        users(j.jenkins.getItem("app-deploy"));
        Path yaml = dir.resolve("bad.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: true\n"
                + "    productionStagePattern: \"Deploy to [prod\"\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            assertDoesNotThrow(() -> ConfigurationAsCode.get().configure(yaml.toString()));
            assertTrue(logs.getMessages().stream().anyMatch(w -> w.contains("is not a valid regular expression")),
                    "never silently: " + logs.getMessages());
        }

        ProbeBuilds.classifyNow(store);
        HtmlPage page = browser().login("admin").goTo("dora-metrics/");
        assertEquals(200, page.getWebResponse().getStatusCode());
        assertTrue(lineText(page).startsWith(LINE + "the default Production Stage Pattern" + LINE_END), lineText(page));
        DomElement details = line(page).querySelector("details");
        assertNotNull(details);
        assertFalse(details.hasAttribute("open"));
        assertNotNull(details.querySelector("summary"));
        DomElement pattern = details.querySelector("code");
        assertEquals(DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN, pattern.getTextContent());
        assertEquals("1.2/week", page.getElementById("kpi-df-value").asNormalizedText(), "five deploys in 30 days");

        JSONObject rest = overview(as("admin"));
        assertEquals("production_stage", rest.getString("deployments_from"));
        assertEquals("5.0/day", rest.getJSONObject("deployment_frequency").getString("value"));
        try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "admin", tokens.get("admin"))) {
            ToolResult result = client.call("getDoraOverview", args("days", 1));
            assertFalse(result.isError(), result.text());
            assertEquals(rest.toString(), result.data().toString());
        }
    }

    @Test
    void theOverviewToolSaysWhatCountsAsADeployment() throws Exception {
        users();
        try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "alice", tokens.get("alice"))) {
            JSONArray listed = client.listTools().getJSONArray("tools");
            String overview = null;
            for (int i = 0; i < listed.size(); i++) {
                if ("getDoraOverview".equals(listed.getJSONObject(i).getString("name"))) {
                    overview = listed.getJSONObject(i).getString("description");
                }
            }
            assertNotNull(overview);
            assertTrue(overview.contains("deployments_from is every_build when every successful build of a tracked job "
                    + "counts as a deployment, or production_stage when only builds that ran a stage matching the "
                    + "Production Stage Pattern setting count, and the builds of a job that never recorded a stage "
                    + "when its job name matches."), overview);
            assertTrue(overview.contains("pending_builds, the builds whose names are not checked against the pattern yet, "
                    + "and stage_names_pending, true when there are any."), overview);
            assertTrue(overview.contains("so counts may be low, and rates and times cover the checked builds only."), overview);
            assertTrue(overview.contains("and the frequency is N/A when none ran, or while those that ran are not checked yet."),
                    overview);
            assertTrue(overview.contains("Besides the builds of the period, pending_builds counts a job's builds since its settling "
                    + "successful deployment before the period when the job has a successful deployment in it. That is the "
                    + "last successful deployment before the period that was still the newest finished deployment when it "
                    + "ended, so no newer deployment had already finished. pending_builds also counts a job's builds "
                    + "after the period that finish no later than a successful deployment of the period, since one of "
                    + "those can still decide whether that deployment fixed anything, and a recovery it could change "
                    + "is left out. A lead time after a build not checked yet is left out, since that build may have "
                    + "deployed the commits."),
                overview);
            assertTrue(overview.contains("A recovery after a build not checked yet is left out too, since that build may have "
                    + "started or ended a failure."), overview);
            assertFalse(overview.contains("missing deployments"), "pending figures are not only short: " + overview);
            // the rule as README states it
            assertTrue(overview.contains("stages with the same name in one build count as attempts of one stage"), overview);
            assertTrue(overview.contains("so a build whose only matching attempts were aborted is not a deployment."), overview);
            assertTrue(overview.contains("A name that failed and never passed or was unstable makes a failed deployment."),
                    overview);
            assertTrue(overview.contains("so it is UNSTABLE when the build was"), overview);
            assertTrue(overview.contains("so an aborted or not built one is not a deployment."), overview);
            assertFalse(overview.contains("a matching stage that never passed is a failed deployment"), overview);
        }
    }

    /** The note for {@code builds} builds not checked yet, as the pages and the script say it. */
    private static String pending(long builds) {
        return builds == 1 ? "1 build is not checked against the pattern yet and is left out, so counts may be low, and rates "
                + "and times cover the checked builds only."
                : builds + " builds are not checked against the pattern yet and are left out, so counts may be low, and "
                + "rates and times cover the checked builds only.";
    }

    @Test
    void buildsNotCheckedYetAreCountedInTheApiAndOnThePages() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        CountDownLatch testing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ProbeBuilds.beforeTesting(store, () -> {
            testing.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            stageMode(DEFAULT_PATTERN);
            assertTrue(testing.await(60, TimeUnit.SECONDS), "the background check is testing the first name");
            JSONObject first = overviewNow(browser());
            assertEquals(11, first.getInt("pending_builds"), "every build of the day waits for its names: " + first);
            assertTrue(first.getBoolean("stage_names_pending"), first.toString());
            assertEquals("N/A", first.getJSONObject("deployment_frequency").getString("value"), "and none is counted yet");
            HtmlPage page = dashboardNow();
            DomElement note = page.getElementById("dora-names-pending");
            assertNotNull(note, page.asXml());
            assertEquals(pending(11), note.asNormalizedText());
            HtmlPage jobTab = tabNow("app-deploy");
            DomElement tabNote = jobTab.getElementById("dora-names-pending");
            assertNotNull(tabNote, "the job tab says so too");
            assertEquals(pending(3), tabNote.asNormalizedText(), "for its own three builds");
            assertEquals("N/A", frequencyCard(jobTab), "none of them is counted yet");
            assertNull(note(jobTab), "so the tab does not say none ran: " + jobTab.asNormalizedText());
        } finally {
            ProbeBuilds.beforeTesting(store, null);
            release.countDown();
        }

        JSONObject last = overview(browser());
        assertEquals(0, last.getInt("pending_builds"), last.toString());
        assertFalse(last.getBoolean("stage_names_pending"), last.toString());
        assertEquals("5.0/day", last.getJSONObject("deployment_frequency").getString("value"));
        assertNull(dashboard().getElementById("dora-names-pending"));
        assertNull(tab("app-deploy").getElementById("dora-names-pending"));

        settings("deploymentsFromProductionStage", false);
        JSONObject everyBuild = overview(browser());
        assertFalse(everyBuild.has("stage_names_pending") || everyBuild.has("pending_builds"),
                "every build counts, so no stage name is checked: " + everyBuild);
    }

    @Test
    void theDashboardScriptShowsThePendingNoteFromTheOverviewAndTakesItAway() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        stageMode(DEFAULT_PATTERN);
        ProbeBuilds.classifyNow(store);
        JenkinsRule.WebClient wc = j.createWebClient();
        // HtmlUnit cannot parse Chart.js, so its error is let through
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics/");
        wc.waitForBackgroundJavaScript(10_000);
        assertNull(page.getElementById("dora-names-pending"), "every name is checked");

        page.executeJavaScript("showNamesPending(3); showNamesPending(7)");
        DomElement note = page.getElementById("dora-names-pending");
        assertNotNull(note, page.asXml());
        assertEquals(pending(7), note.asNormalizedText());
        assertEquals("dora-deployments-from", note.getPreviousElementSibling().getId(), "right under the line it qualifies");
        assertEquals(1, page.getByXPath("//*[@id='dora-names-pending']").size(), "one note however often the cards load");
        assertEquals("status", note.getAttribute("role"));
        page.executeJavaScript("showNamesPending(1)");
        assertEquals(pending(1), page.getElementById("dora-names-pending").asNormalizedText());

        page.executeJavaScript("showNamesPending(0)");
        assertNull(page.getElementById("dora-names-pending"));
        page.executeJavaScript("showNamesPending(undefined)");
        assertNull(page.getElementById("dora-names-pending"), "an every_build answer has no count");
    }

    /** The figures of an overview that depend on the pattern. */
    private static String figures(JSONObject overview) {
        return overview.getJSONObject("deployment_frequency").getString("value") + " "
                + overview.getJSONObject("lead_time").getString("value") + " " + overview.getString("deployments_from");
    }

    @Test
    void aPatternChangedDuringARequestDoesNotMixTwoPatternsInOneOverview() throws Exception {
        long now = System.currentTimeMillis();
        ProbeBuilds.record(store, now - HOUR);
        ProbeBuilds.build(store, "pay", 1, now - 2 * HOUR, 30_000, "SUCCESS", "main",
                List.of(new MetricsStore.CommitRow("c1", now - 3 * HOUR)), "Deploy to production=SUCCESS");
        stageMode(DEFAULT_PATTERN);
        JSONObject deploys = overview(browser());
        stageMode("Smoke.*");
        JSONObject smoke = overview(browser());
        assertNotEquals(figures(deploys), figures(smoke), "the two patterns give other figures");

        stageMode(DEFAULT_PATTERN);
        MetricsStore.setInstance(null);
        MetricsStore fresh = MetricsStore.getInstance();
        ProbeBuilds.classifyNow(fresh);
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean(true);
        ProbeBuilds.beforeStageRead(fresh, () -> {
            if (once.compareAndSet(true, false)) {
                try {
                    stageMode("Smoke.*");
                    // the answers are now for the new pattern
                    ProbeBuilds.classifyNow(fresh);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        JSONObject during = overviewNow(browser());
        ProbeBuilds.beforeStageRead(fresh, null);
        assertTrue(!once.get(), "the setting changed while the request was reading");
        assertEquals("N/A N/A production_stage", figures(during),
                "the pattern read when the request began, whose answers are gone, and never the new one's figures");
        assertEquals(12, during.getInt("pending_builds"), "so every build of the day is left out and counted: " + during);
        assertNotEquals(figures(smoke), figures(during));

        // the box unchecked while the request reads: the answer still says where its figures came from
        stageMode(DEFAULT_PATTERN);
        MetricsStore.setInstance(null);
        MetricsStore again = MetricsStore.getInstance();
        ProbeBuilds.classifyNow(again);
        java.util.concurrent.atomic.AtomicBoolean off = new java.util.concurrent.atomic.AtomicBoolean(true);
        ProbeBuilds.beforeStageRead(again, () -> {
            if (off.compareAndSet(true, false)) {
                try {
                    settings("deploymentsFromProductionStage", false);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        JSONObject unchecked = overviewNow(browser());
        ProbeBuilds.beforeStageRead(again, null);
        assertTrue(!off.get(), "the box was unchecked while the request was reading");
        assertEquals(figures(deploys), figures(unchecked), "the setting read when the request began");
        assertTrue(unchecked.has("stage_names_pending"), unchecked.toString());
    }

    @Test
    void theOverviewGivesTheBuildFailureRateInBothModesInTheApiAndTheTool() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        users(j.jenkins.getItem("app-deploy"), j.jenkins.getItem("app-pr-skip"), j.jenkins.getItem("app-smoke-fails"));

        for (boolean everyBuild : new boolean[] {true, false}) {
            settings("deploymentsFromProductionStage", !everyBuild, "productionStagePattern", DEFAULT_PATTERN);
            for (String user : new String[] {"admin", "alice"}) {
                String which = (everyBuild ? "every build, " : "stage mode, ") + user;
                boolean admin = "admin".equals(user);
                JSONObject rest = overview(as(user));
                assertTrue(rest.has("build_failure_rate"), which + ": " + rest);
                JSONObject builds = rest.getJSONObject("build_failure_rate");
                JSONObject deployments = rest.getJSONObject("change_failure_rate");
                assertEquals("Build Failure Rate", builds.getString("name"), which);
                assertEquals(admin ? "36.4%" : "28.6%", builds.getString("value"), which + ", 4 of 11 builds or 2 of 7 failed");
                assertEquals(admin ? 400.0 / 11 : 200.0 / 7, builds.getDouble("raw_value"), 1e-9, which);
                assertEquals("N/A", builds.getString("band"), which + ", the bands rate deployments, not builds");
                assertEquals("#6e7781", builds.getString("color"), which);
                if (everyBuild) {
                    assertEquals(deployments.getString("value"), builds.getString("value"), which);
                    assertEquals(deployments.getDouble("raw_value"), builds.getDouble("raw_value"), 0.0, which);
                } else {
                    assertEquals(admin ? "44.4%" : "40.0%", deployments.getString("value"),
                            which + ", 4 of 9 deployments or 2 of 5 failed");
                }
                try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), user, tokens.get(user))) {
                    ToolResult result = client.call("getDoraOverview", args("days", 1));
                    assertFalse(result.isError(), result.text());
                    assertEquals(rest.toString(), result.data().toString(), which);
                }
            }
        }
    }

    @Test
    void theBuildFailureRateHasNothingToMeasureWithoutAFinishedBuild() throws Exception {
        ProbeBuilds.build(store, "app-deploy", 1, System.currentTimeMillis() - HOUR, "ABORTED", "Deploy to production=SUCCESS");

        for (boolean everyBuild : new boolean[] {true, false}) {
            settings("deploymentsFromProductionStage", !everyBuild, "productionStagePattern", DEFAULT_PATTERN);
            JSONObject overview = overview(browser());
            assertTrue(overview.has("build_failure_rate"), overview.toString());
            JSONObject builds = overview.getJSONObject("build_failure_rate");
            assertEquals("N/A", builds.getString("value"), builds.toString());
            assertEquals("N/A", builds.getString("band"), builds.toString());
            assertTrue(builds.get("raw_value") instanceof net.sf.json.JSONNull, builds.toString());
        }
    }

    @Test
    void theDashboardShowsTheBuildFailureRateUnderTheFailureCardInStageMode() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        assertNull(dashboard().getElementById("dora-build-failure-rate"), "the fail rate is the build failure rate");

        stageMode(DEFAULT_PATTERN);
        HtmlPage page = dashboard();
        assertEquals("44.4%", page.getElementById("kpi-cfr-value").asNormalizedText());
        assertEquals(BUILD_RATE + "36.4%", buildRateText(page));
        DomNode card = page.getFirstByXPath("//div[@class='jenkins-card'][div[@class='jenkins-card__title' and "
                + "normalize-space()='Change Fail Rate']]");
        assertNotNull(card, page.asXml());
        assertTrue(card.isAncestorOf(buildRate(page)), "it is read with the failure card");

        stageMode("Release to production");
        page = dashboard();
        assertEquals("N/A", page.getElementById("kpi-cfr-value").asNormalizedText(), "nothing deployed yet");
        assertEquals(BUILD_RATE + "36.4%", buildRateText(page));
    }

    @Test
    void theBuildFailureRateLineTakesItsValueAsText() throws Exception {
        stageMode("<script>alert(1)</script>|" + DEFAULT_PATTERN);
        JenkinsRule.WebClient wc = j.createWebClient();
        // HtmlUnit cannot parse Chart.js, so its error is let through and the charts are stubbed below
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);
        assertEquals(BUILD_RATE + "N/A", buildRateText(page), "an empty store");
        assertEquals(1, buildRate(page).getChildElementCount(), "the value is the only element in the line");

        String value = "<img src=x onerror=alert(1)>";
        page.executeJavaScript("window.fetch = function(url) {"
                + "  var body = { period_days: 7, time_zone: 'UTC', retention_days: 365, trends: [],"
                + "    slowest: [], most_failing: [], most_improved: [], flakiest: [],"
                + "    build_failure_rate: { name: 'Build Failure Rate', value: '" + value + "', band: 'N/A' } };"
                + "  return Promise.resolve({ ok: true, status: 200, json: function() { return Promise.resolve(body); } });"
                + "};"
                + "renderBuildChart = function() {}; renderDurationChart = function() {}; renderSparklines = function() {};");
        page.executeJavaScript("setDays(7, null);");
        wc.waitForBackgroundJavaScript(5_000);
        assertEquals(value, String.valueOf(page.executeJavaScript(
                "(function() { var e = document.getElementById('kpi-bfr-value'); return e ? e.textContent : 'missing'; })()")
                .getJavaScriptResult()), "a new period sets the value, as text");
        assertEquals("0", String.valueOf(page.executeJavaScript(
                "String(document.querySelectorAll('#dora-build-failure-rate img').length)").getJavaScriptResult()),
                "no markup was made from it");
    }

    @Test
    void aDatabaseThatCannotBeReadLeavesTheBuildFailureRateAtNotAvailable() throws Exception {
        ProbeBuilds.record(store, System.currentTimeMillis() - HOUR);
        stageMode(DEFAULT_PATTERN);
        ProbeBuilds.classifyNow(store);
        Path db = store.getDatabaseFile().toPath();
        Files.move(db, db.resolveSibling("metrics.db.moved"));
        try {
            HtmlPage page = dashboardNow();
            assertNotNull(page.getElementById("dora-store-error"), page.asXml());
            assertEquals("N/A", page.getElementById("kpi-cfr-value").asNormalizedText());
            assertEquals(BUILD_RATE + "N/A", buildRateText(page));
            assertEquals(BUILD_RATE + "N/A", buildRateText(tabNow("app-deploy")));
        } finally {
            Files.move(db.resolveSibling("metrics.db.moved"), db);
        }
    }

    @Test
    void theOverviewToolDescribesTheBuildFailureRate() throws Exception {
        users();
        try (McpTestClient client = McpTestClient.open(Transport.STREAMABLE, j.getURL(), "alice", tokens.get("alice"))) {
            JSONArray listed = client.listTools().getJSONArray("tools");
            String overview = null;
            for (int i = 0; i < listed.size(); i++) {
                if ("getDoraOverview".equals(listed.getJSONObject(i).getString("name"))) {
                    overview = listed.getJSONObject(i).getString("description");
                }
            }
            assertNotNull(overview);
            assertTrue(overview.contains("Then all four metrics follow only those builds"), overview);
            assertTrue(overview.contains("build_failure_rate is the share of failed builds among the builds that passed, "
                    + "were unstable or failed, so it equals change_failure_rate under every_build. It is not rated, so "
                    + "its band is N/A, and its raw_value is null when no build finished."), overview);
        }
    }

    @Test
    void theJobTabShowsItsBuildFailureRateInStageMode() throws Exception {
        long now = System.currentTimeMillis();
        ProbeBuilds.record(store, now - HOUR);
        // a failed build that runs no deploy stage: it deploys nothing, so only the build failure rate moves
        ProbeBuilds.build(store, "app-pr-skip", 3, now - HOUR / 2, "FAILURE", "Build=FAILURE");

        assertNull(buildRate(tab("app-pr-skip")), "the default mode shows no extra line");

        stageMode(DEFAULT_PATTERN);
        HtmlPage page = tab("app-pr-skip");
        DomNode card = page.getFirstByXPath("//div[@class='jenkins-card'][div[@class='jenkins-card__title' and "
                + "normalize-space()='Change Fail Rate']]");
        assertNotNull(card, page.asXml());
        assertEquals("N/A", ((DomNode) card.querySelector(".dora-card-value")).asNormalizedText(),
                "the job deploys nothing");
        assertEquals(BUILD_RATE + "33.3%", buildRateText(page), "1 of its 3 finished builds failed");
        assertTrue(card.isAncestorOf(buildRate(page)), "the line is read with the failure card");
    }
}
