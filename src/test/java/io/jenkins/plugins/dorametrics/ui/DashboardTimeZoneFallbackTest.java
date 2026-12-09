package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A browser can name a time zone that Jenkins' Java does not know, and the API refuses it. The
 * dashboard then loads anyway, counting days in Jenkins' zone, and says so in its status line.
 */
@WithJenkins
class DashboardTimeZoneFallbackTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
    }

    /** The dashboard with fetch answered by a stub that refuses {@code refusedParameter} whenever tz is sent. */
    private HtmlPage dashboard(String refusedParameter) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        // HtmlUnit cannot parse Chart.js, so its error is let through and the charts are stubbed below
        wc.getOptions().setThrowExceptionOnScriptError(false);
        HtmlPage page = wc.goTo("dora-metrics");
        wc.waitForBackgroundJavaScript(10_000);
        page.executeJavaScript("window.calls = [];"
                + "window.fetch = function(url) {"
                + "  calls.push(url);"
                + "  var refused = url.indexOf('tz=') >= 0;"
                + "  var body = refused ? { error: 'refused', parameter: '" + refusedParameter + "' }"
                + "    : { period_days: 30, time_zone: 'Asia/Kolkata', retention_days: 365, trends: [],"
                + "        slowest: [], most_failing: [], most_improved: [], flakiest: [] };"
                + "  return Promise.resolve({ ok: !refused, status: refused ? 400 : 200,"
                + "    json: function() { return Promise.resolve(body); } });"
                + "};"
                + "renderBuildChart = function() {}; renderDurationChart = function() {}; renderSparklines = function() {};"
                + "viewerTz = 'Mars/Olympus';");
        return page;
    }

    private static String js(HtmlPage page, String expression) {
        return String.valueOf(page.executeJavaScript(expression).getJavaScriptResult());
    }

    /**
     * The parts the page holds as not loaded for the period on screen. Read from the page's own
     * record, because HtmlUnit ignores the second argument of classList.toggle.
     */
    private static String failed(HtmlPage page) {
        return js(page, "Object.keys(failedParts).join(',')");
    }

    @Test
    void onFirstLoadAZoneJenkinsDoesNotKnowFallsBackToItsOwnAndSaysSo() throws Exception {
        HtmlPage page = dashboard("tz");
        page.executeJavaScript("loadAll(true);");
        page.getWebClient().waitForBackgroundJavaScript(5_000);

        String calls = js(page, "calls.join(' | ')");
        assertTrue(calls.contains("tz=Mars%2FOlympus"), calls);
        assertTrue(calls.matches(".*\\| [^|]*/dora-api/trends\\?days=30$"), "asked again without tz: " + calls);
        assertEquals(2, calls.split(" \\| ").length, calls);
        assertEquals("", failed(page), js(page, "document.getElementById('dora-load-error').textContent"));
        assertEquals("", js(page, "document.getElementById('dora-load-error').textContent"));
        assertEquals("Days are counted in the time zone of Jenkins, Asia/Kolkata, because it does not know yours, Mars/Olympus.",
                js(page, "document.getElementById('dora-range-note').textContent"));
        assertEquals("status", js(page, "document.getElementById('dora-range-note').getAttribute('role')"));
        assertTrue(js(page, "document.getElementById('dora-export-csv').href").endsWith("format=csv&days=30"),
                "the CSV link follows too");
    }

    @Test
    void aNewPeriodAsksEveryPartAgainOnceAndKeepsTheNote() throws Exception {
        HtmlPage page = dashboard("tz");
        page.executeJavaScript("setDays(7, null);");
        page.getWebClient().waitForBackgroundJavaScript(5_000);

        String[] calls = js(page, "calls.join(' | ')").split(" \\| ");
        assertEquals(8, calls.length, String.join(" | ", calls));
        for (int i = 0; i < 4; i++) {
            assertTrue(calls[i].contains("tz=Mars%2FOlympus"), calls[i]);
            assertFalse(calls[4 + i].contains("tz="), calls[4 + i]);
        }
        assertEquals("", failed(page), js(page, "document.getElementById('dora-load-error').textContent"));
        assertTrue(js(page, "document.getElementById('dora-range-note').textContent").startsWith(
                "Days are counted in the time zone of Jenkins, Asia/Kolkata, because it does not know yours, Mars/Olympus."));

        // later periods go straight to Jenkins' zone
        page.executeJavaScript("calls = []; setDays(30, null);");
        page.getWebClient().waitForBackgroundJavaScript(5_000);
        assertEquals(4, js(page, "calls.join(' | ')").split(" \\| ").length);
        assertFalse(js(page, "calls.join(' | ')").contains("tz="));
        assertEquals("", failed(page));
    }

    @Test
    void anotherRefusedParameterIsNotAskedAgain() throws Exception {
        HtmlPage page = dashboard("days");
        page.executeJavaScript("loadAll(true);");
        page.getWebClient().waitForBackgroundJavaScript(5_000);

        assertEquals(1, js(page, "calls.join(' | ')").split(" \\| ").length);
        assertEquals("charts", failed(page));
        assertEquals("Could not load the charts for this period. Reload the page to try again.",
                js(page, "document.getElementById('dora-load-error').textContent"));
        assertEquals("", js(page, "document.getElementById('dora-range-note').textContent"));
    }
}
