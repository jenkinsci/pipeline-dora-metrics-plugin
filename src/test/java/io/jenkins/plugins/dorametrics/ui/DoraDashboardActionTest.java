package io.jenkins.plugins.dorametrics.ui;

import hudson.model.RootAction;
import jenkins.model.Jenkins;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlButton;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.JenkinsRule.WebClient;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraMetric;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.util.DurationFormatter;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class DoraDashboardActionTest {

    private JenkinsRule j;

    @Test
    void extensionRegistered() {
        DoraDashboardAction action = Jenkins.get().getExtensionList(RootAction.class)
                .get(DoraDashboardAction.class);
        assertNotNull(action, "DoraDashboardAction should be registered");
        assertEquals("dora-metrics", action.getUrlName());
        assertEquals("DORA Metrics", action.getDisplayName());
        assertNotNull(action.getIconFileName());
    }

    /** Nothing to rate, so every metric is N/A, and not because a read or a calculation failed. */
    @Test
    void anEmptyStoreGivesNotAvailableForEveryMetric() {
        try (LogRecorder failures = failures()) {
            DoraDashboardAction action = new DoraDashboardAction();
            assertNotAvailable("Deployment Frequency", action.getDeploymentFrequency());
            assertNotAvailable("Change Lead Time", action.getLeadTime());
            assertNotAvailable("Failed Deployment Recovery Time", action.getMedianTimeToRestore());
            assertNotAvailable("Change Fail Rate", action.getChangeFailureRate());
            assertEquals(List.of(), failures.getMessages());
        }
    }

    /** A card the database cannot fill shows N/A under its own name. */
    @Test
    void aCardTheDatabaseCannotReadKeepsItsName(@TempDir Path dir) throws Exception {
        byte[] noise = new byte[8192];
        new Random(42).nextBytes(noise);
        Files.write(dir.resolve("metrics.db"), noise);
        MetricsStore.setInstance(TestStores.at(dir));
        try {
            DoraDashboardAction action = new DoraDashboardAction();
            assertNotAvailable("Deployment Frequency", action.getDeploymentFrequency());
            assertNotAvailable("Change Lead Time", action.getLeadTime());
            assertNotAvailable("Failed Deployment Recovery Time", action.getMedianTimeToRestore());
            assertNotAvailable("Change Fail Rate", action.getChangeFailureRate());
        } finally {
            MetricsStore.setInstance(null);
        }
    }

    /**
     * DORA's names, under DORA's two groups: Throughput over the first three cards and
     * Instability over the last. Each group is a region named by its heading, an h2 under the
     * app bar's h1, and each sparkline is named after its card.
     */
    @Test
    void theCardsCarryDorasNamesUnderThroughputAndInstability() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        DomElement row = page.getFirstByXPath("//div[@data-dora-part='cards']");
        assertEquals(List.of("Throughput: Deployment Frequency, Change Lead Time, Failed Deployment Recovery Time",
                "Instability: Change Fail Rate"), CardGroups.of(page, row, "h2"));
        List<String> sparklines = new ArrayList<>();
        for (Object canvas : row.getByXPath(".//canvas[contains(@class, 'dora-sparkline')]")) {
            sparklines.add(((DomElement) canvas).getAttribute("aria-label"));
        }
        assertEquals(List.of("Deployment frequency by day over the selected period",
                "Change lead time by day over the selected period",
                "Failed deployment recovery time by day over the selected period",
                "Change fail rate by day over the selected period"), sparklines);
    }

    /** Nothing to rank, so every ranking is empty, and not because a read or a ranking failed. */
    @Test
    void anEmptyStoreGivesEmptyRankings() {
        try (LogRecorder failures = failures()) {
            DoraDashboardAction action = new DoraDashboardAction();
            assertEmpty("Slowest Pipelines", action.getSlowestPipelines());
            assertEmpty("Most Failing Pipelines", action.getMostFailingPipelines());
            assertEmpty("Most Improved Pipelines", action.getMostImprovedPipelines());
            assertEmpty("Flakiest Pipelines", action.getFlakiestPipelines());
            assertEmpty("Slowest Stages", action.getSlowestStages());
            assertEmpty("Most Failing Stages", action.getMostFailingStages());
            assertEquals(List.of(), failures.getMessages());
        }
    }

    /**
     * Warnings from the dashboard, for a metric or ranking it could not work out, and from the
     * store, for a read that failed. The page shows both like an empty store, so only these tell
     * them apart. The store is opened first, so its warning about a network filesystem is left out.
     */
    private static LogRecorder failures() {
        MetricsStore.getInstance();
        return new LogRecorder().record(DoraDashboardAction.class, Level.WARNING)
                .record(MetricsStore.class, Level.WARNING).capture(20);
    }

    private static void assertNotAvailable(String name, DoraMetric metric) {
        assertNotNull(metric, name);
        assertEquals(name, metric.name);
        assertEquals("N/A", metric.displayValue, name);
        assertEquals(DoraBand.NONE, metric.band, name);
    }

    private static void assertEmpty(String name, List<?> ranking) {
        assertNotNull(ranking, name);
        assertEquals(List.of(), ranking, name);
    }

    @Test
    void aRankingThatFailsSaysSoInTheLog(@TempDir Path dir) {
        MetricsStore.setInstance(TestStores.withFailingRankings(dir));
        try (LogRecorder logs = new LogRecorder().record(DoraDashboardAction.class, Level.WARNING).capture(10)) {
            DoraDashboardAction action = new DoraDashboardAction();
            assertTrue(action.getSlowestPipelines().isEmpty());
            assertTrue(action.getMostFailingPipelines().isEmpty());
            assertTrue(action.getMostImprovedPipelines().isEmpty());
            assertTrue(action.getFlakiestPipelines().isEmpty());
            assertTrue(action.getSlowestStages().isEmpty());
            assertTrue(action.getMostFailingStages().isEmpty());

            assertEquals(List.of(
                    "Could not rank Slowest Pipelines for the dashboard",
                    "Could not rank Most Failing Pipelines for the dashboard",
                    "Could not rank Most Improved Pipelines for the dashboard",
                    "Could not rank Flakiest Pipelines for the dashboard",
                    "Could not rank Slowest Stages for the dashboard",
                    "Could not rank Most Failing Stages for the dashboard"), logs.getMessages());
            assertTrue(logs.getRecords().stream().allMatch(r -> r.getThrown() instanceof IllegalStateException));
        } finally {
            MetricsStore.setInstance(null);
        }
    }

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
    }

    private WebClient noJsClient() {
        WebClient wc = j.createWebClient();
        wc.setJavaScriptEnabled(false);
        return wc;
    }

    @Test
    void dashboardPageLoads() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        assertNotNull(page, "Dashboard page should load");
        assertEquals(200, page.getWebResponse().getStatusCode());
    }

    @Test
    void historyNoticeDisappearsAfterTheFirstImport() throws Exception {
        WebClient client = noJsClient();
        HtmlPage page = client.goTo("dora-metrics/");
        DomElement notice = page.getElementById("dora-history-notice");
        assertNotNull(notice);
        assertEquals("status", notice.getAttribute("role"));
        assertTrue(notice.asNormalizedText().contains("a few minutes"));
        assertTrue(notice.asNormalizedText().contains("Import history"));

        DoraGlobalConfiguration.get().markHistoryImportDone();
        HtmlPage imported = client.goTo("dora-metrics/");
        assertNull(imported.getElementById("dora-history-notice"));
    }

    @Test
    void readersSeeTheNoticeWithoutTheAdminInstruction() throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ).everywhere().to("viewer"));
        HtmlPage page = noJsClient().login("viewer").goTo("dora-metrics/");
        DomElement notice = page.getElementById("dora-history-notice");
        assertNotNull(notice);
        assertTrue(notice.asNormalizedText().contains("a few minutes"));
        assertFalse(notice.asNormalizedText().contains("Import history"));
    }

    @Test
    void storeErrorSuppressesTheHistoryNotice() throws Exception {
        Path db = MetricsStore.getInstance().getDatabaseFile().toPath();
        Path moved = Files.move(db, db.resolveSibling("metrics.db.moved"));
        try {
            HtmlPage page = noJsClient().goTo("dora-metrics/");
            assertNotNull(page.getElementById("dora-store-error"));
            assertNull(page.getElementById("dora-history-notice"));
        } finally {
            Files.move(moved, db);
        }
    }

    /**
     * The KPI cards are rendered server-side, and dora-dashboard.js refreshes them
     * by id when the date range changes. Without these ids the cards silently kept
     * showing the initial period while the trend charts updated (issue #3), so the
     * ids are part of the contract between the view and the script.
     */
    @Test
    void kpiCardsExposeIdsForDateRangeRefresh() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        String html = page.getWebResponse().getContentAsString();
        for (String slug : new String[] {"df", "lt", "mttr", "cfr"}) {
            assertTrue(html.contains("id=\"kpi-" + slug + "-value\""),
                    "KPI value element id=kpi-" + slug + "-value must exist so the "
                            + "date-range handler can refresh it");
            assertTrue(html.contains("id=\"kpi-" + slug + "-band\""),
                    "KPI band element id=kpi-" + slug + "-band must exist so the "
                            + "date-range handler can refresh it");
        }
    }

    @Test
    void tablesHaveSmallClass() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        List<DomElement> tables = page.getByXPath("//table[contains(@class, 'jenkins-table')]");
        assertFalse(tables.isEmpty(), "Dashboard should have tables");
        for (DomElement table : tables) {
            String classes = table.getAttribute("class");
            assertTrue(classes.contains("jenkins-table--small"),
                    "Table should have jenkins-table--small: " + classes);
        }
    }

    @Test
    void dashboardHasAppBar() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        // l:app-bar renders with id="view-message" or class containing "jenkins-app-bar"
        List<DomElement> appBars = page.getByXPath("//*[contains(@class, 'jenkins-app-bar')]");
        assertFalse(appBars.isEmpty(), "Dashboard should have an app bar");
    }

    @Test
    void activeButtonHasPrimaryClass() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        // The default active button (30d) should have jenkins-button--primary
        List<DomElement> primaryBtns = page.getByXPath(
                "//button[contains(@class, 'dora-date-btn') and contains(@class, 'jenkins-button--primary')]");
        assertEquals(1, primaryBtns.size(), "Exactly one date button should be primary");
        assertEquals("30", primaryBtns.get(0).getAttribute("data-days"));

        // All other date buttons should be tertiary
        List<DomElement> tertiaryBtns = page.getByXPath(
                "//button[contains(@class, 'dora-date-btn') and contains(@class, 'jenkins-button--tertiary')]");
        assertEquals(4, tertiaryBtns.size(), "Four date buttons should be tertiary");
    }

    /** The chart picks its unit from the durations and names it on its axis, so the title names none. */
    @Test
    void durationCardLeavesTheUnitToTheChart() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        DomElement title = page.getFirstByXPath("//canvas[@id='chart-duration']/ancestor::div[@class='jenkins-card']"
                + "/div[@class='jenkins-card__title']");
        assertNotNull(title, "the duration chart sits in a card with a title");
        assertEquals("Average Build Duration", title.getTextContent().trim());
    }

    @Test
    void defaultDateRangeCoversThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "String(daysSince(document.getElementById('dora-from').value))"));
    }

    @Test
    void ninetyDayRangeIsPreservedAfterRefresh() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);

        HtmlButton button = page.getFirstByXPath("//button[@data-days='90']");
        assertNotNull(button, "90-day button should exist");

        button.click();
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("90", js(page,
                "new URLSearchParams(window.location.search).get('days')"));
        page = (HtmlPage) page.refresh();
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("90", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));

        String csvHref = js(page,
                "document.getElementById('dora-export-csv').getAttribute('href')");

        assertTrue(csvHref.contains("days=90"),
                "CSV link should request days=90, got: " + csvHref);
    }

    @Test
    void customDateRangeIsPreservedAfterRefresh() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);

        HtmlInput from = page.getHtmlElementById("dora-from");
        HtmlInput to = page.getHtmlElementById("dora-to");

        from.setValue("2026-11-01");
        to.setValue("2026-11-15");

        HtmlButton apply = page.getHtmlElementById("dora-apply-date");
        apply.click();
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("2026-11-01", js(page,
                "new URLSearchParams(window.location.search).get('from')"));
        assertEquals("2026-11-15", js(page,
                "new URLSearchParams(window.location.search).get('to')"));
        page = (HtmlPage) page.refresh();
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("2026-11-01", js(page,
                "document.getElementById('dora-from').value"));
        assertEquals("2026-11-15", js(page,
                "document.getElementById('dora-to').value"));

        String csvHref = js(page,
                "document.getElementById('dora-export-csv').getAttribute('href')");

        assertTrue(csvHref.contains("from=2026-11-01"),
                "CSV link should contain the custom start date, got: " + csvHref);
        assertTrue(csvHref.contains("to=2026-11-15"),
                "CSV link should contain the custom end date, got: " + csvHref);
    }

    @Test
    void customDateRangePreservesLeadingZerosInYears() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo("dora-metrics?from=0999-12-30&to=0999-12-31");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("0999-12-30", js(page,
                "document.getElementById('dora-from').value"));
        assertEquals("0999-12-31", js(page,
                "document.getElementById('dora-to').value"));
    }

    @Test
    void unusablePresetOpensOnThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo("dora-metrics?days=15");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));
        assertEquals("30", js(page,
                "new URLSearchParams(window.location.search).get('days')"));

        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('from')"));
    }

    @Test
    void futureStartDateOpensOnThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo(
                "dora-metrics?from=2099-01-01&to=2099-01-15");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));
        assertEquals("30", js(page,
                "new URLSearchParams(window.location.search).get('days')"));

        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('from')"));
    }

    @Test
    void reversedDateRangeOpensOnThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo(
                "dora-metrics?from=2026-11-15&to=2026-11-01");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));
        assertEquals("30", js(page,
                "new URLSearchParams(window.location.search).get('days')"));
        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('from')"));
        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('to')"));
    }

    @Test
    void futureEndDateIsCappedAtToday() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo(
                "dora-metrics?from=2026-12-20&to=2099-01-15");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals(
                js(page, "localDate(new Date())"),
                js(page, "document.getElementById('dora-to').value"));
        assertEquals(
                "2026-12-20",
                js(page, "document.getElementById('dora-from').value"));
        assertEquals(
                "2026-12-20",
                js(page, "new URLSearchParams(window.location.search).get('from')"));
        assertEquals(
                js(page, "localDate(new Date())"),
                js(page, "new URLSearchParams(window.location.search).get('to')"));
    }

    @Test
    void incompleteDateRangeOpensOnThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo("dora-metrics?from=2026-11-01");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));
        assertEquals("30", js(page,
                "new URLSearchParams(window.location.search).get('days')"));

        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('from')"));
    }

    @Test
    void malformedDateRangeOpensOnThirtyDays() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);

        HtmlPage page = wc.goTo(
                "dora-metrics?from=2026-02-30&to=2026-03-01");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("30", js(page,
                "document.querySelector('.dora-date-btn.jenkins-button--primary').getAttribute('data-days')"));
        assertEquals("30", js(page,
                "new URLSearchParams(window.location.search).get('days')"));

        assertEquals("false", js(page,
                "new URLSearchParams(window.location.search).has('from')"));
    }

    @Test
    void periodButtonsFillDateFields() throws Exception {
        WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);

        for (int days : new int[] {7, 90, 180, 365, 30}) {
            HtmlButton button = page.getFirstByXPath("//button[@data-days='" + days + "']");
            assertNotNull(button, "period button for " + days + " days should exist");
            button.click();
            wc.waitForBackgroundJavaScript(10_000);

            assertEquals(String.valueOf(days), js(page,
                    "String(daysSince(document.getElementById('dora-from').value))"));
            assertEquals(js(page, "localDate(new Date())"), js(page,
                    "document.getElementById('dora-to').value"));
            String csvHref = js(page, "document.getElementById('dora-export-csv').getAttribute('href')");
            assertTrue(csvHref.contains("days=" + days),
                    "CSV link should still request days=" + days + ", got: " + csvHref);
        }
    }

    /** The page script, run in the page: the unit it picks and the durations it speaks, as the rankings print them. */
    @Test
    void durationChartScriptPicksItsUnitAndSpeaksLikeTheRankings() throws Exception {
        WebClient wc = j.createWebClient();
        // HtmlUnit cannot parse Chart.js, so its error is let through and the chart is stubbed below
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);

        assertEquals("Seconds", js(page, "durationUnit(119999).title"));
        assertEquals("Minutes", js(page, "durationUnit(120000).title"));
        assertEquals("Minutes", js(page, "durationUnit(7199999).title"));
        assertEquals("Hours", js(page, "durationUnit(7200000).title"));

        assertEquals("59 seconds", js(page, "spokenDuration(59999)"));
        assertEquals("1 minute", js(page, "spokenDuration(60000)"));
        assertEquals("19 minutes 35 seconds", js(page, "spokenDuration(1175999)"));
        // a tie of tenths rounds up, as %.1f does in the formatter
        assertEquals("1.2 hours", js(page, "spokenDuration(4140000)"));
        assertEquals("1.2h", DurationFormatter.format(4140000));
        assertEquals("2 hours", js(page, "spokenDuration(7199999)"));
        assertEquals("1.5 days", js(page, "spokenDuration(125280000)"));
        assertEquals("1.5d", DurationFormatter.format(125280000));

        // the chart itself, with Chart.js swapped for a stub that keeps the config
        js(page, "window.renderStub = function(trends, item) {"
                + " var made = []; window._durChart = null;"
                + " window.Chart = function(el, config) { this.config = config; this.destroy = function() {}; made.push(this); };"
                + " renderDurationChart(trends);"
                + " var c = made[0].config, ds = c.data.datasets[0];"
                + " return [ds.label, c.options.scales.y.title.text, ds.data.join(','), c.options.plugins.tooltip.callbacks.label(item),"
                + "   document.getElementById('chart-duration').getAttribute('aria-label')].join('|');"
                + "}");
        assertEquals("Avg Duration|Seconds|83.795,|Avg Duration: 1m 23s"
                + "|Average build duration by day over the selected period, 1 minute 23 seconds over all 1 build",
                js(page, "renderStub([{ date: '2026-03-10', total_builds: 1, avg_duration_ms: 83795, avg_duration: '1m 23s' },"
                        + " { date: '2026-03-11', total_builds: 0, avg_duration_ms: 0, avg_duration: null }], { dataIndex: 0 })"));
        // a day without builds whose duration is null draws the same
        assertEquals("Avg Duration|Seconds|83.795,|Avg Duration: 1m 23s"
                + "|Average build duration by day over the selected period, 1 minute 23 seconds over all 1 build",
                js(page, "renderStub([{ date: '2026-03-10', total_builds: 1, avg_duration_ms: 83795, avg_duration: '1m 23s' },"
                        + " { date: '2026-03-11', total_builds: 0, avg_duration_ms: null, avg_duration: null }], { dataIndex: 0 })"));
        // an older server sends no text, and a mean of 59999.5 ms is cut to 59 s as the rankings cut it
        assertEquals("Avg Duration|Seconds|59.9995|Avg Duration: 59.9995 s"
                + "|Average build duration by day over the selected period, 59 seconds over all 2 builds",
                js(page, "renderStub([{ date: '2026-03-10', total_builds: 2, avg_duration_ms: 59999.5 }],"
                        + " { dataIndex: 0, formattedValue: '59.9995' })"));
    }

    private static String js(HtmlPage page, String expression) {
        return String.valueOf(page.executeJavaScript(expression).getJavaScriptResult());
    }

    @Test
    void dashboardHasDoraSections() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        List<DomElement> sections = page.getByXPath("//*[contains(@class, 'dora-toggle')]");
        assertTrue(sections.size() >= 3, "Dashboard should have collapsible sections");
    }

    @Test
    void tableLinksHaveLinkClass() throws Exception {
        // Create a real job AND seed build data so the filter passes
        j.createFreeStyleProject("test-link-job");
        MetricsStore.getInstance().insertBuild("test-link-job", 1,
                System.currentTimeMillis(), 5000, "SUCCESS", "USER", "main");
        HtmlPage page = noJsClient().goTo("dora-metrics");
        List<DomElement> tableLinks = page.getByXPath(
                "//table[contains(@class, 'jenkins-table')]//a[contains(@class, 'jenkins-table__link')]");
        // With one build, at least the slowest pipelines table should have a link
        assertFalse(tableLinks.isEmpty(), "Table links should have jenkins-table__link class");
    }

    @Test
    void rankingsFilterByJobPermission() throws Exception {
        // Create jobs and seed build data
        j.createFreeStyleProject("visible-job");
        j.createFreeStyleProject("hidden-job");

        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        store.insertBuild("visible-job", 1, now, 5000, "SUCCESS", "USER", "main");
        store.insertBuild("hidden-job", 1, now, 5000, "SUCCESS", "USER", "main");
        // Also seed a non-existent job (simulates renamed/deleted job)
        store.insertBuild("deleted-job", 1, now, 5000, "SUCCESS", "USER", "main");

        // Without security, all existing jobs visible, deleted-job filtered out
        DoraDashboardAction action = new DoraDashboardAction();
        List<RankedPipeline> slowest = action.getSlowestPipelines();
        assertTrue(slowest.stream().anyMatch(p -> p.jobName.equals("visible-job")),
                "Should see visible-job");
        assertTrue(slowest.stream().anyMatch(p -> p.jobName.equals("hidden-job")),
                "Should see hidden-job");
        assertFalse(slowest.stream().anyMatch(p -> p.jobName.equals("deleted-job")),
                "Should NOT see deleted-job (no longer exists in Jenkins)");
    }

    @Test
    void collapsibleSectionsHaveChevrons() throws Exception {
        HtmlPage page = noJsClient().goTo("dora-metrics");
        List<DomElement> toggles = page.getByXPath("//*[contains(@class, 'dora-toggle')]");
        for (DomElement toggle : toggles) {
            List<DomElement> chevrons = toggle.getByXPath(".//span[contains(@class, 'dora-chevron')]");
            assertFalse(chevrons.isEmpty(),
                    "Each toggle section should have a chevron: " + toggle.getTextContent().trim());
        }
    }
}
