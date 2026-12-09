package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import net.sf.json.JSONArray;
import net.sf.json.JSONNull;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.htmlunit.html.DomNode;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A metric with nothing to measure reads as null, never as 0, because 0 is a real value for three of
 * the four. Counts stay 0, they are counts. Deployment frequency over a date range is per calendar day.
 */
@WithJenkins
class NothingToMeasureTest {

    private static final long HOUR = 3_600_000L;
    private static final String[] METRICS = {"deployment_frequency", "lead_time", "mttr", "change_failure_rate"};

    private JenkinsRule j;
    private MetricsStore store;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
    }

    private JSONObject ok(String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        Page page = wc.goTo(path, null);
        assertEquals(200, page.getWebResponse().getStatusCode(), path + " " + page.getWebResponse().getContentAsString());
        return JSONObject.fromObject(page.getWebResponse().getContentAsString());
    }

    private static String daysAgo(int n) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(n).toString();
    }

    private static long hourOf(int daysAgo, int hour) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(daysAgo).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + hour * HOUR;
    }

    private static void assertNothingToMeasure(JSONObject metric, String label) {
        assertEquals("N/A", metric.getString("value"), label + " " + metric);
        assertEquals("N/A", metric.getString("band"), label + " " + metric);
        assertEquals("#6e7781", metric.getString("color"), label + " " + metric);
        assertInstanceOf(JSONNull.class, metric.get("raw_value"), label + " " + metric);
    }

    @Test
    void aPeriodWithNothingToMeasureIsNullNotZero() throws Exception {
        JSONObject overview = ok("dora-api/overview?from=" + daysAgo(5) + "&to=" + daysAgo(3) + "&tz=UTC");
        for (String metric : METRICS) {
            assertNothingToMeasure(overview.getJSONObject(metric), metric);
        }
        // the rolling window too
        JSONObject rolling = ok("dora-api/overview?days=7");
        for (String metric : METRICS) {
            assertNothingToMeasure(rolling.getJSONObject(metric), metric);
        }
        JSONObject day = ok("dora-api/trends?from=" + daysAgo(5) + "&to=" + daysAgo(5) + "&tz=UTC")
                .getJSONArray("trends").getJSONObject(0);
        assertEquals(0, day.getInt("total_builds"));
        assertEquals(0, day.getInt("successful"));
        assertEquals(0, day.getInt("failed"));
        assertEquals(0, day.getInt("deployments"));
        assertInstanceOf(JSONNull.class, day.get("avg_duration_ms"), day.toString());
        assertInstanceOf(JSONNull.class, day.get("avg_duration"), day.toString());
    }

    @Test
    void onlyAbortedOrNotBuiltIsNothingToRate() throws Exception {
        store.insertBuild("app", 1, hourOf(4, 9), 1000, "ABORTED", "SCM", "main");
        store.insertBuild("app", 2, hourOf(4, 10), 1000, "NOT_BUILT", "SCM", "main");
        JSONObject overview = ok("dora-api/overview?from=" + daysAgo(5) + "&to=" + daysAgo(3) + "&tz=UTC");
        assertNothingToMeasure(overview.getJSONObject("deployment_frequency"), "deployment_frequency");
        assertNothingToMeasure(overview.getJSONObject("change_failure_rate"), "change_failure_rate");
        JSONObject day = ok("dora-api/trends?from=" + daysAgo(4) + "&to=" + daysAgo(4) + "&tz=UTC")
                .getJSONArray("trends").getJSONObject(0);
        // two builds ran, so the day has a duration
        assertEquals(2, day.getInt("total_builds"));
        assertEquals(1000.0, day.getDouble("avg_duration_ms"), 0.0);
    }

    @Test
    void aMeasuredZeroStaysZero() throws Exception {
        // built but never deployed rates Low, and a clean run has a failure rate of 0 percent
        store.insertBuild("broken", 1, hourOf(4, 9), 1000, "FAILURE", "SCM", "main");
        JSONObject broken = ok("dora-api/overview?from=" + daysAgo(5) + "&to=" + daysAgo(3) + "&tz=UTC");
        assertEquals("Low", broken.getJSONObject("deployment_frequency").getString("band"));
        assertEquals("0.0/day", broken.getJSONObject("deployment_frequency").getString("value"));
        assertEquals(0.0, broken.getJSONObject("deployment_frequency").getDouble("raw_value"), 0.0);

        store.insertBuild("clean", 1, hourOf(10, 9), 1000, "SUCCESS", "SCM", "main");
        JSONObject clean = ok("dora-api/overview?from=" + daysAgo(11) + "&to=" + daysAgo(9) + "&tz=UTC");
        assertEquals("Elite", clean.getJSONObject("change_failure_rate").getString("band"));
        assertEquals(0.0, clean.getJSONObject("change_failure_rate").getDouble("raw_value"), 0.0);
        assertNothingToMeasure(clean.getJSONObject("mttr"), "mttr");
    }

    @Test
    void aWholeDayRangeIsDividedByItsDays() throws Exception {
        for (int i = 0; i < 7; i++) {
            store.insertBuild("app", i + 1, hourOf(4, 0) + i * 9 * HOUR, 1000, "SUCCESS", "SCM", "main");
        }
        JSONObject overview = ok("dora-api/overview?from=" + daysAgo(4) + "&to=" + daysAgo(2) + "&tz=UTC");
        assertEquals(3, overview.getInt("period_days"));
        assertEquals(7 / 3.0, overview.getJSONObject("deployment_frequency").getDouble("raw_value"), 0.0);
    }

    @Test
    void aRangeOverADaylightSavingChangeIsDividedByItsCalendarDays() throws Exception {
        // two past changes, one of each kind, kept inside retention, so the answer never depends on today
        DoraGlobalConfiguration.get().setRetentionDays(36_500);
        ZoneId paris = ZoneId.of("Europe/Paris");
        ZoneOffsetTransition spring = paris.getRules().nextTransition(Instant.parse("2026-01-01T00:00:00Z"));
        ZoneOffsetTransition autumn = paris.getRules().nextTransition(Instant.parse("2025-07-01T00:00:00Z"));
        assertTrue(spring.isGap() && autumn.isOverlap(), spring + " " + autumn);
        int number = 0;
        for (ZoneOffsetTransition change : List.of(spring, autumn)) {
            LocalDate first = change.getInstant().atZone(paris).toLocalDate().minusDays(1);
            LocalDate last = first.plusDays(2);
            long start = first.atStartOfDay(paris).toInstant().toEpochMilli();
            for (int i = 0; i < 6; i++) {
                store.insertBuild("app", ++number, start + i * 10 * HOUR, 1000, "SUCCESS", "SCM", "main");
            }
            JSONObject overview = ok("dora-api/overview?from=" + first + "&to=" + last + "&tz=Europe/Paris");
            assertEquals(3, overview.getInt("period_days"), first.toString());
            assertEquals(6 / 3.0, overview.getJSONObject("deployment_frequency").getDouble("raw_value"), 0.0,
                    "6 deployments over 3 calendar days from " + first + ", one of them "
                            + (change.isGap() ? 23 : 25) + " hours long");
            JSONArray points = ok("dora-api/trends?from=" + first + "&to=" + last + "&tz=Europe/Paris").getJSONArray("trends");
            int deployments = 0;
            for (int i = 0; i < points.size(); i++) {
                deployments += points.getJSONObject(i).getInt("deployments");
            }
            assertEquals(6, deployments, first.toString());
        }
    }

    @Test
    void theCardsAndTheJobTabShowNothingToRateAsNA() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        HtmlPage dashboard = wc.goTo("dora-metrics");
        assertEquals("N/A", dashboard.getElementById("kpi-df-value").getTextContent().trim());
        assertEquals("N/A", dashboard.getElementById("kpi-df-band").getTextContent().trim());
        // on the job tab the second row of cards starts with its deployment frequency
        HtmlPage tab = wc.getPage(app, "dora-metrics");
        DomNode frequency = tab.querySelectorAll(".dora-cards").get(1);
        assertEquals("N/A", frequency.querySelector(".dora-card-value").getTextContent().trim());
        assertEquals("N/A", frequency.querySelector(".dora-card-band").getTextContent().trim());
    }
}
