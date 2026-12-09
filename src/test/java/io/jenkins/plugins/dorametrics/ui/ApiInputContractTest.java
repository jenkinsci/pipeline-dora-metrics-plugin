package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the read endpoints do with a parameter they cannot use as given. A value with no meaning
 * is refused with a 400 whose error says why and whose parameter names it. A value that is only
 * too large is capped, and the answer says what was used.
 */
@WithJenkins
class ApiInputContractTest {

    private static final String[] PERIOD_ENDPOINTS = {"overview", "pipelines", "stages", "trends", "export", "export?format=csv"};
    private static final String[] RANKINGS = {"pipelines", "stages"};

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
        MetricsStore.getInstance();
    }

    private Page get(String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc.goTo(path, null);
    }

    private JSONObject ok(String path) throws Exception {
        Page page = get(path);
        assertEquals(200, page.getWebResponse().getStatusCode(), path + " " + page.getWebResponse().getContentAsString());
        return JSONObject.fromObject(page.getWebResponse().getContentAsString());
    }

    /** A 400 in JSON, naming the parameter, with a message that says why. */
    private JSONObject refused(String path, String parameter, String message) throws Exception {
        Page page = get(path);
        String body = page.getWebResponse().getContentAsString();
        assertEquals(400, page.getWebResponse().getStatusCode(), path + " " + body);
        assertTrue(page.getWebResponse().getContentType().startsWith("application/json"), path);
        JSONObject error = JSONObject.fromObject(body);
        assertEquals(parameter, error.getString("parameter"), path + " " + body);
        assertTrue(error.getString("error").contains(message), path + " " + body);
        assertEquals(2, error.size(), "only error and parameter: " + body);
        return error;
    }

    /** The endpoint with its query, joined to more parameters. */
    private static String at(String endpoint, String query) {
        return "dora-api/" + endpoint + (endpoint.contains("?") ? "&" : "?") + query;
    }

    private static String daysAgo(int n) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(n).toString();
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Test
    void daysAndLimitBelowOneOrNotWholeAreRefused() throws Exception {
        for (String endpoint : PERIOD_ENDPOINTS) {
            for (String days : new String[] {"0", "-1", "abc", "7d", "30.5"}) {
                refused(at(endpoint, "days=" + days), "days",
                        "days is " + days + ". Give a whole number of days, 1 or more.");
            }
            // a space is shown, so the reason can be seen
            refused(at(endpoint, "days=%207"), "days", "days is \\u00207. Give a whole number of days, 1 or more.");
        }
        for (String endpoint : RANKINGS) {
            for (String limit : new String[] {"0", "-3", "all", "1.5"}) {
                refused(at(endpoint, "days=7&limit=" + limit), "limit",
                        "limit is " + limit + ". Give a whole number of rows, 1 or more.");
            }
        }
    }

    @Test
    void daysAndLimitAboveTheCapAreCappedAndSaidSo() throws Exception {
        for (String endpoint : new String[] {"overview", "pipelines", "stages", "trends", "export"}) {
            assertEquals(3650, ok(at(endpoint, "days=99999")).getInt("period_days"), endpoint);
            assertEquals(3650, ok(at(endpoint, "days=99999999999")).getInt("period_days"), endpoint);
        }
        for (String endpoint : RANKINGS) {
            assertEquals(100, ok(at(endpoint, "days=7&limit=500")).getInt("limit"), endpoint);
            assertEquals(7, ok(at(endpoint, "days=7&limit=7")).getInt("limit"), endpoint);
            assertEquals(10, ok(at(endpoint, "days=7")).getInt("limit"), endpoint);
        }
        // the dashboard's Top N raises the cap
        DoraGlobalConfiguration.get().setDashboardTopN(250);
        assertEquals(250, ok("dora-api/stages?days=7&limit=500").getInt("limit"));
        assertEquals(3650, ok("dora-api/overview?from=0001-01-01&to=" + daysAgo(0) + "&tz=UTC").getInt("period_days"));
    }

    @Test
    void aReversedRangeIsRefused() throws Exception {
        for (String endpoint : PERIOD_ENDPOINTS) {
            refused(at(endpoint, "from=" + daysAgo(2) + "&to=" + daysAgo(9) + "&tz=UTC"), "from",
                    "from, " + daysAgo(2) + ", is after to, " + daysAgo(9) + ". Give the earlier date as from.");
        }
    }

    @Test
    void aRangeWhollyInTheFutureIsRefused() throws Exception {
        String soon = LocalDate.now(ZoneOffset.UTC).plusDays(2).toString();
        String later = LocalDate.now(ZoneOffset.UTC).plusDays(5).toString();
        for (String endpoint : PERIOD_ENDPOINTS) {
            refused(at(endpoint, "from=" + soon + "&to=" + later + "&tz=UTC"), "from",
                    "from, " + soon + ", is after today, " + daysAgo(0) + " in UTC. A range has to start by today.");
        }
        // an end after today still stops at today
        assertEquals(3, ok("dora-api/overview?from=" + daysAgo(2) + "&to=" + later + "&tz=UTC").getInt("period_days"));
    }

    @Test
    void anUnknownTimeZoneIsRefusedAndTheZoneUsedIsStated() throws Exception {
        for (String endpoint : PERIOD_ENDPOINTS) {
            for (String tz : new String[] {"Mars/Olympus", "IST", "PST", "Etc/Unknown"}) {
                refused(at(endpoint, "days=7&tz=" + encoded(tz)), "tz", "tz " + tz + " is not a time zone. "
                        + "Use a region such as Europe/Paris, an offset such as +05:30, which is %2B05:30 in a URL, "
                        + "or UTC, not an abbreviation.");
            }
        }
        for (String endpoint : new String[] {"overview", "pipelines", "stages", "trends", "export"}) {
            assertEquals("Asia/Kolkata", ok(at(endpoint, "days=7&tz=Asia/Kolkata")).getString("time_zone"), endpoint);
            assertEquals("+05:30", ok(at(endpoint, "days=7&tz=%2B05:30")).getString("time_zone"), endpoint);
            assertEquals(ZoneId.systemDefault().getId(), ok(at(endpoint, "days=7")).getString("time_zone"), endpoint);
            assertEquals("UTC", ok(at(endpoint, "from=" + daysAgo(3) + "&to=" + daysAgo(1) + "&tz=UTC")).getString("time_zone"));
        }
    }

    @Test
    void aPlusLeftUnencodedInTheUrlIsStillTheOffset() throws Exception {
        // the server reads tz=+05:30 as " 05:30"
        for (String endpoint : PERIOD_ENDPOINTS) {
            Page plus = get(at(endpoint, "days=7&tz=+05:30"));
            assertEquals(200, plus.getWebResponse().getStatusCode(), endpoint + " " + plus.getWebResponse().getContentAsString());
        }
        for (String endpoint : new String[] {"overview", "pipelines", "stages", "trends", "export"}) {
            assertEquals("+05:30", ok(at(endpoint, "days=7&tz=+05:30")).getString("time_zone"), endpoint);
            assertEquals("+05:30", ok(at(endpoint, "from=" + daysAgo(3) + "&to=" + daysAgo(1) + "&tz=+05:30"))
                    .getString("time_zone"), endpoint);
        }
    }

    @Test
    void aZoneInTheWrongCaseIsRefusedWithTheIdMeant() throws Exception {
        for (String endpoint : PERIOD_ENDPOINTS) {
            refused(at(endpoint, "days=7&tz=utc"), "tz", "tz utc is not a time zone. Zone ids are case sensitive, use UTC.");
            refused(at(endpoint, "days=7&tz=asia/kolkata"), "tz",
                    "tz asia/kolkata is not a time zone. Zone ids are case sensitive, use Asia/Kolkata.");
        }
    }

    @Test
    void aMissingDateAndAMalformedOneGetTheirOwnMessage() throws Exception {
        String dates = " from and to must both be dates, as YYYY-MM-DD.";
        for (String endpoint : PERIOD_ENDPOINTS) {
            assertEquals("from is missing." + dates, refused(at(endpoint, "to=" + daysAgo(1)), "from", "").getString("error"));
            assertEquals("to is missing." + dates, refused(at(endpoint, "from=" + daysAgo(1)), "to", "").getString("error"));
            assertEquals("to is not a date: 30-11-2026." + dates,
                    refused(at(endpoint, "from=" + daysAgo(3) + "&to=30-11-2026"), "to", "").getString("error"));
            assertEquals("from is out of range: +300000000-01-01. The year goes from 1 to 9999." + dates,
                    refused(at(endpoint, "from=%2B300000000-01-01&to=" + daysAgo(1)), "from", "").getString("error"));
        }
    }

    @Test
    void aRefusedValueIsNeverRepeatedAsMarkupOrOnANewLine() throws Exception {
        String hostile = "<script>alert(1)</script>\r\nX-Injected: yes";
        for (String endpoint : PERIOD_ENDPOINTS) {
            for (String query : new String[] {"days=" + encoded(hostile), "tz=" + encoded(hostile),
                    "from=" + encoded(hostile) + "&to=" + daysAgo(1)}) {
                Page page = get(at(endpoint, query));
                String body = page.getWebResponse().getContentAsString();
                assertEquals(400, page.getWebResponse().getStatusCode(), body);
                assertFalse(body.contains("<") || body.contains(">") || body.contains("\r") || body.contains("\n")
                        || body.contains("\\r") || body.contains("\\n") || body.contains("X-Injected: yes"), body);
                assertTrue(JSONObject.fromObject(body).getString("error").contains("\\u003cscript\\u003ealert\\u00281\\u0029"), body);
                assertEquals(null, page.getWebResponse().getResponseHeaderValue("X-Injected"), query);
            }
        }
        // a long value is cut
        String error = refused("dora-api/overview?tz=" + "A".repeat(5000), "tz", "tz " + "A".repeat(40) + "...").getString("error");
        assertTrue(error.length() < 200, error);
    }

    @Test
    void permissionIsCheckedBeforeAnyParameterIsRead() throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy().grant(Jenkins.ADMINISTER).everywhere().to("admin"));
        for (String endpoint : PERIOD_ENDPOINTS) {
            Page page = get(at(endpoint, "days=0&tz=Mars/Olympus"));
            String body = page.getWebResponse().getContentAsString();
            assertTrue(page.getUrl().getPath().endsWith("/login"), endpoint + " ended at " + page.getUrl());
            assertFalse(body.contains("Mars/Olympus") || body.contains("\"parameter\""), endpoint);
        }
    }
}
