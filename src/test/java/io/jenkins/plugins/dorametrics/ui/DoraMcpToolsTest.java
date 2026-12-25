package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.User;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.ToolResult;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.Transport;
import jenkins.model.Jenkins;
import jenkins.security.ApiTokenProperty;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.InputStream;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP tools answer each user exactly what the REST API answers that user, over both
 * transports of the MCP Server plugin, signed in with an API token. admin may do anything,
 * alice has Overall/Read and may read only open-app, nobody is signed in without Overall/Read.
 * team/secret-app is a job alice may not read, and old-app was deleted, which leaves its
 * history detached under {@code old-app@deleted-<ms>}. Where the tools differ from the endpoints
 * on purpose, for unknown jobs, trends over a year and long stage names, the tests say so.
 */
@WithJenkins
class DoraMcpToolsTest {

    private static final long HOUR = 3_600_000L;
    private static final long DAY = 24 * HOUR;

    /** Stage names of more than 200 characters, and one of exactly 200, that open-app runs. */
    private static final String LONG_STAGE = "open-" + "long".repeat(60);
    private static final String EMOJI_STAGE = "x".repeat(199) + "\uD83D\uDE00" + "tail";
    private static final String EXACT_STAGE = "y".repeat(200);

    /** Tool name and the endpoint it mirrors. */
    private static final Map<String, String> TOOLS = new LinkedHashMap<>();

    static {
        TOOLS.put("getDoraOverview", "overview");
        TOOLS.put("getDoraPipelineRankings", "pipelines");
        TOOLS.put("getDoraStageRankings", "stages");
        TOOLS.put("getDoraTrends", "trends");
    }

    private JenkinsRule j;
    private MetricsStore store;
    private final Map<String, String> tokens = new HashMap<>();
    private String detached;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        MetricsStore.setInstance(null);
        store = MetricsStore.getInstance();
        FreeStyleProject open = j.createFreeStyleProject("open-app");
        MockFolder team = j.createFolder("team");
        team.createProject(FreeStyleProject.class, "secret-app");
        FreeStyleProject old = j.createFreeStyleProject("old-app");

        long now = System.currentTimeMillis();
        for (int i = 1; i <= 4; i++) {
            long day = now - (6 - i) * DAY;
            long id = store.insertBuild("open-app", i, day, 60_000L * i, i == 2 ? "FAILURE" : "SUCCESS", "SCM", "main");
            store.insertStage(id, "open-build", 20_000L * i, "SUCCESS");
            store.insertStage(id, "open-test", 30_000L * i, i == 2 ? "FAILURE" : "SUCCESS");
            if (i == 1) {
                store.insertStage(id, LONG_STAGE, 1_000L, "SUCCESS");
                store.insertStage(id, EMOJI_STAGE, 1_000L, "SUCCESS");
                store.insertStage(id, EXACT_STAGE, 1_000L, "SUCCESS");
            }
            long secret = store.insertBuild("team/secret-app", i, day + HOUR, 300_000L, i == 3 ? "FAILURE" : "SUCCESS", "SCM", "release");
            store.insertStage(secret, "secret-deploy", 250_000L, i == 3 ? "FAILURE" : "SUCCESS");
            long gone = store.insertBuild("old-app", i, day + 2 * HOUR, 120_000L, "FAILURE", "SCM", "main");
            store.insertStage(gone, "old-package", 90_000L, "FAILURE");
        }
        old.delete();
        for (String name : store.getAllJobNames()) {
            if (name.startsWith("old-app" + MetricsStore.DELETED_MARKER)) {
                detached = name;
            }
        }
        assertNotNull(detached, "deleting old-app detaches its history");

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(open).to("alice"));
        for (String user : new String[] {"admin", "alice", "nobody"}) {
            tokens.put(user, User.getById(user, true).getProperty(ApiTokenProperty.class).generateNewToken("mcp").plainValue);
        }
    }

    private McpTestClient mcp(Transport transport, String user) throws Exception {
        return McpTestClient.open(transport, j.getURL(), user, user == null ? null : tokens.get(user));
    }

    private Page rest(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        if (user != null) {
            wc.withBasicCredentials(user, tokens.get(user));
        }
        return wc.goTo(path, null);
    }

    /** The endpoint a tool mirrors, with the tool's arguments as the query. */
    private static String path(String tool, JSONObject args) {
        StringBuilder path = new StringBuilder("dora-api/").append(TOOLS.get(tool));
        for (Object key : args.keySet()) {
            path.append(path.indexOf("?") < 0 ? '?' : '&').append(key).append('=')
                    .append(URLEncoder.encode(args.getString((String) key), StandardCharsets.UTF_8));
        }
        return path.toString();
    }

    private String restJson(String user, String tool, JSONObject args) throws Exception {
        Page page = rest(user, path(tool, args));
        assertEquals(200, page.getWebResponse().getStatusCode(), path(tool, args));
        return page.getWebResponse().getContentAsString();
    }

    /** One JSON text per value: json-lib writes 0.0 as 0, as the REST API does. */
    private static String canonical(String json) {
        return JSONObject.fromObject(json).toString();
    }

    /** Tool arguments, numbers sent as JSON numbers. */
    private static JSONObject args(Object... pairs) {
        JSONObject args = new JSONObject();
        for (int i = 0; i < pairs.length; i += 2) {
            args.element((String) pairs[i], pairs[i + 1]);
        }
        return args;
    }

    /** The error every caller gets for a job it may not ask about. */
    private static String noSuchJob(String name) {
        return "No such job " + name + ". Give the exact full name, as getJobs gives it in fullName.";
    }

    /** A stage name as the tools give it, 200 characters, then an ellipsis. */
    private static String cut(String name) {
        int[] points = name.codePoints().toArray();
        return points.length <= 200 ? name : new String(points, 0, 200) + "\u2026";
    }

    /** The endpoint's JSON with the stage names cut as the tools cut them. */
    private static String withStageNamesCut(String tool, String json) {
        JSONObject answer = JSONObject.fromObject(json);
        if ("getDoraStageRankings".equals(tool)) {
            for (String ranking : new String[] {"slowest", "most_failing"}) {
                JSONArray rows = answer.getJSONArray(ranking);
                for (int i = 0; i < rows.size(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    row.put("stage", cut(row.getString("stage")));
                }
            }
        }
        return answer.toString();
    }

    /** Refused before the tool ran, by the schema or as a tool error, with no data in the answer. */
    private static void assertRefused(JSONObject response, String label) {
        boolean refused = response.has("error") || response.getJSONObject("result").optBoolean("isError", false);
        assertTrue(refused, label + ": " + response);
        assertFalse(response.toString().contains("period_days") || response.toString().contains("\"slowest\""),
                label + ": " + response);
    }

    private static String day(int daysAgo) {
        return LocalDate.now(ZoneOffset.UTC).minusDays(daysAgo).toString();
    }

    private void assertSameAsRest(McpTestClient client, String user, String tool, JSONObject args, String label) throws Exception {
        ToolResult result = client.call(tool, args);
        assertFalse(result.isError(), label + " " + tool + " " + args + ": " + result.text());
        assertEquals(canonical(withStageNamesCut(tool, restJson(user, tool, args))), canonical(result.data().toString()),
                label + " " + tool + " " + args);
    }

    @Test
    void listsTheFourToolsAsReadOnly() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "alice")) {
                JSONArray tools = client.listTools().getJSONArray("tools");
                for (String name : TOOLS.keySet()) {
                    JSONObject tool = null;
                    for (int i = 0; i < tools.size(); i++) {
                        if (name.equals(tools.getJSONObject(i).getString("name"))) {
                            tool = tools.getJSONObject(i);
                        }
                    }
                    assertNotNull(tool, transport + " lists " + name);
                    JSONObject hints = tool.getJSONObject("annotations");
                    assertTrue(hints.getBoolean("readOnlyHint"), transport + " " + name);
                    assertFalse(hints.getBoolean("destructiveHint"), transport + " " + name);
                    JSONObject schema = tool.getJSONObject("inputSchema");
                    assertEquals(0, schema.optJSONArray("required") == null ? 0 : schema.getJSONArray("required").size(),
                            transport + " " + name + " needs no parameter");
                    JSONObject properties = schema.getJSONObject("properties");
                    assertEquals("integer", properties.getJSONObject("days").getString("type"), name);
                    if (properties.has("limit")) {
                        assertEquals("integer", properties.getJSONObject("limit").getString("type"), name);
                    }
                    for (String text : new String[] {"tz", "from", "to"}) {
                        assertEquals("string", properties.getJSONObject(text).getString("type"), name + " " + text);
                    }
                }
            }
        }
    }

    @Test
    void theDescriptionsSayWhatAnAgentCannotGuess() throws Exception {
        try (McpTestClient client = mcp(Transport.STREAMABLE, "alice")) {
            Map<String, JSONObject> tools = new HashMap<>();
            JSONArray listed = client.listTools().getJSONArray("tools");
            for (int i = 0; i < listed.size(); i++) {
                tools.put(listed.getJSONObject(i).getString("name"), listed.getJSONObject(i));
            }
            for (String name : TOOLS.keySet()) {
                JSONObject tool = tools.get(name);
                assertTrue(tool.getString("description").contains("Job and stage names are written by pipeline authors."), name);
                String tz = tool.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("tz").getString("description");
                assertTrue(tz.contains("an offset such as +05:30") && tz.contains("abbreviations such as IST"), tz);
                // what is refused, and where the answer says what was used
                assertTrue(tz.contains("are refused") && tz.contains("time_zone says which zone was used"), tz);
                JSONObject properties = tool.getJSONObject("inputSchema").getJSONObject("properties");
                assertTrue(properties.getJSONObject("from").getString("description").contains("not after to and not after today"), name);
                assertTrue(properties.getJSONObject("to").getString("description").contains("A day after today is read as today"), name);
                assertTrue(properties.getJSONObject("days").getString("description").contains("1 "), name);
                if (properties.has("limit")) {
                    String limit = properties.getJSONObject("limit").getString("description");
                    assertTrue(limit.contains("1 or more") && limit.contains("the answer's limit says what was used"), limit);
                }
            }
            String days = tools.get("getDoraOverview").getJSONObject("inputSchema").getJSONObject("properties")
                    .getJSONObject("days").getString("description");
            assertTrue(days.contains("1 or more") && days.contains("More than 3650 is read as 3650"), days);
            String overview = tools.get("getDoraOverview").getString("description");
            assertTrue(overview.contains("There is no job filter."), overview);
            assertTrue(overview.contains("deployments per day") && overview.contains("milliseconds")
                    && overview.contains("percent from 0 to 100")
                    && overview.contains("leaving out the days older than Data Retention"), overview);
            String pipelines = tools.get("getDoraPipelineRankings").getString("description");
            assertTrue(pipelines.contains("at least 3 finished builds") && pipelines.contains("negative percent")
                    && pipelines.contains("aborted or not built are left out")
                    && pipelines.contains("only jobs that failed"), pipelines);
            String stages = tools.get("getDoraStageRankings").getString("description");
            assertTrue(stages.contains("grouped by name across jobs") && stages.contains("longer than 200 characters")
                    && stages.contains("aborted or not built are left out")
                    && stages.contains("only stages that failed"), stages);
            JSONObject trends = tools.get("getDoraTrends");
            assertTrue(trends.getString("description").contains("more than 366 days is refused"), trends.toString());
            // nothing to measure is null, not 0
            assertTrue(overview.contains("no build in the period ended in success, unstable or failure, has value and band "
                    + "N/A and raw_value null"), overview);
            assertTrue(trends.getString("description").contains("avg_duration_ms on a day without builds"), trends.toString());
            // the day's times are medians, as on the cards
            assertTrue(trends.getString("description").contains("The two times are that day's medians."), trends.toString());
            String job = trends.getJSONObject("inputSchema").getJSONObject("properties").getJSONObject("job").getString("description");
            assertTrue(job.contains("as getJobs gives it in fullName") && job.contains("Case matters."), job);
            // in stage mode only some day figures follow deployments
            assertTrue(trends.getString("description").contains("deployments, change_failure_rate, lead_time_ms and "
                    + "restore_time_ms follow production deployments, while total_builds, successful, failed and "
                    + "avg_duration_ms stay builds"), trends.toString());
        }
    }

    /** The overview names the metrics as DORA does, and says which key holds each, since mttr no longer reads like its name. */
    @Test
    void theOverviewNamesTheMetricsAsDoraDoesAndSaysTheirKeys() throws Exception {
        try (McpTestClient client = mcp(Transport.STREAMABLE, "alice")) {
            JSONArray listed = client.listTools().getJSONArray("tools");
            String overview = null;
            for (int i = 0; i < listed.size(); i++) {
                if ("getDoraOverview".equals(listed.getJSONObject(i).getString("name"))) {
                    overview = listed.getJSONObject(i).getString("description");
                }
            }
            assertNotNull(overview, "getDoraOverview is listed");
            assertTrue(overview.contains("Deployment Frequency, Change Lead Time, Failed Deployment Recovery Time "
                    + "and Change Fail Rate, under the keys deployment_frequency, lead_time, mttr and "
                    + "change_failure_rate."), overview);
            assertFalse(overview.contains("mean time to restore"), overview);
        }
    }

    /** The overview says the two times are medians and where their means are. */
    @Test
    void theOverviewSaysTheTimesAreMediansWithTheMeanInMeanMs() throws Exception {
        try (McpTestClient client = mcp(Transport.STREAMABLE, "alice")) {
            JSONArray listed = client.listTools().getJSONArray("tools");
            String overview = null;
            for (int i = 0; i < listed.size(); i++) {
                if ("getDoraOverview".equals(listed.getJSONObject(i).getString("name"))) {
                    overview = listed.getJSONObject(i).getString("description");
                }
            }
            assertNotNull(overview, "getDoraOverview is listed");
            assertTrue(overview.contains("The two times are medians. Each also has mean_ms, the mean in milliseconds, "
                    + "null when raw_value is null."), overview);
        }
    }

    @Test
    void callersWithoutOverallReadAreNotShownTheTools() throws Exception {
        for (Transport transport : Transport.values()) {
            for (String user : new String[] {"nobody", null}) {
                try (McpTestClient client = mcp(transport, user)) {
                    String listed = client.listTools().toString();
                    for (String tool : TOOLS.keySet()) {
                        assertFalse(listed.contains(tool), transport + " " + user + " is shown " + tool);
                    }
                }
            }
            try (McpTestClient alice = mcp(transport, "alice")) {
                String listed = alice.listTools().toString();
                for (String tool : TOOLS.keySet()) {
                    assertTrue(listed.contains(tool), transport + " alice is shown " + tool);
                }
            }
        }
    }

    /** Like any POST to Jenkins, a call signed in only with the browser's session cookie needs a crumb. */
    @Test
    void aBrowserSessionNeedsACrumbToReachTheTools() throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login("alice");
        String cookies = wc.getCookieManager().getCookies().stream()
                .map(cookie -> cookie.getName() + "=" + cookie.getValue()).collect(Collectors.joining("; "));
        JSONObject crumb = JSONObject.fromObject(wc.goTo("crumbIssuer/api/json", "application/json")
                .getWebResponse().getContentAsString());
        assertEquals(403, initializeWithCookie(cookies, null));
        assertEquals(200, initializeWithCookie(cookies, crumb));
    }

    private int initializeWithCookie(String cookies, JSONObject crumb) throws Exception {
        JSONObject initialize = new JSONObject().element("jsonrpc", "2.0").element("id", 1).element("method", "initialize")
                .element("params", new JSONObject().element("protocolVersion", "2025-03-26")
                        .element("capabilities", new JSONObject())
                        .element("clientInfo", new JSONObject().element("name", "dora-metrics-tests").element("version", "1")));
        HttpRequest.Builder request = HttpRequest.newBuilder(j.getURL().toURI().resolve("mcp-server/mcp"))
                .timeout(Duration.ofSeconds(60))
                .header("Cookie", cookies)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
        if (crumb != null) {
            request.header(crumb.getString("crumbRequestField"), crumb.getString("crumb"));
        }
        HttpResponse<InputStream> response = HttpClient.newHttpClient().send(
                request.POST(HttpRequest.BodyPublishers.ofString(initialize.toString())).build(),
                HttpResponse.BodyHandlers.ofInputStream());
        response.body().close();
        return response.statusCode();
    }

    @Test
    void eachToolAnswersWhatTheEndpointAnswersTheSameUser() throws Exception {
        for (Transport transport : Transport.values()) {
            for (String user : new String[] {"admin", "alice"}) {
                try (McpTestClient client = mcp(transport, user)) {
                    for (String tool : TOOLS.keySet()) {
                        assertSameAsRest(client, user, tool, args(), transport + " " + user);
                        assertSameAsRest(client, user, tool, args("days", 7, "tz", "UTC"), transport + " " + user);
                        assertSameAsRest(client, user, tool, args("from", day(10), "to", day(0), "tz", "UTC"), transport + " " + user);
                    }
                    assertSameAsRest(client, user, "getDoraPipelineRankings", args("days", 7, "limit", 1), transport + " " + user);
                    assertSameAsRest(client, user, "getDoraStageRankings", args("days", 7, "limit", 2), transport + " " + user);
                    assertSameAsRest(client, user, "getDoraTrends", args("job", "open-app", "days", 7, "tz", "UTC"), transport + " " + user);
                }
            }
        }
    }

    @Test
    void aReaderSeesOnlyTheJobsSheMayRead() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient alice = mcp(transport, "alice"); McpTestClient admin = mcp(transport, "admin")) {
                for (String tool : TOOLS.keySet()) {
                    ToolResult asAlice = alice.call(tool, args("days", 7));
                    assertFalse(asAlice.isError(), transport + " " + tool + ": " + asAlice.text());
                    assertFalse(asAlice.text().contains("secret") || asAlice.text().contains("old-"),
                            transport + " " + tool + ": " + asAlice.text());
                }
                assertTrue(alice.call("getDoraStageRankings", args("days", 7)).text().contains("open-test"));
                assertTrue(admin.call("getDoraStageRankings", args("days", 7)).text().contains("secret-deploy"));
                assertTrue(admin.call("getDoraPipelineRankings", args("days", 7)).text().contains("team/secret-app"));
                assertEquals(4, totalBuilds(alice.call("getDoraTrends", args("days", 7)).data()), transport.toString());
                assertEquals(12, totalBuilds(admin.call("getDoraTrends", args("days", 7)).data()), transport.toString());
            }
        }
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
    void withoutOverallReadEveryToolIsRefused() throws Exception {
        for (Transport transport : Transport.values()) {
            for (String user : new String[] {"nobody", null}) {
                try (McpTestClient client = mcp(transport, user)) {
                    for (String tool : TOOLS.keySet()) {
                        ToolResult result = client.call(tool, args("days", 7));
                        assertTrue(result.isError(), transport + " " + user + " " + tool + ": " + result.text());
                        assertTrue(result.text().contains("Overall/Read"), result.text());
                        assertFalse(result.text().contains("period_days"), result.text());
                    }
                }
            }
        }
    }

    @Test
    void anAnonymousCallerCannotAskToRunAsAnotherUser() throws Exception {
        // a tool runs as the signed-in caller only, whatever user the request names
        JSONObject meta = new JSONObject().element("io.jenkins.plugins.mcp.server.Endpoint.userId", "admin");
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, null)) {
                ToolResult result = client.call("getDoraStageRankings", args("days", 7), meta);
                assertTrue(result.isError(), transport + ": " + result.text());
                assertFalse(result.text().contains("secret-deploy"), transport + ": " + result.text());
            }
        }
    }

    @Test
    void detachedHistoryIsForAdministratorsOnly() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient alice = mcp(transport, "alice"); McpTestClient admin = mcp(transport, "admin")) {
                assertTrue(admin.call("getDoraStageRankings", args("days", 7)).text().contains("old-package"));
                ToolResult aliceStages = alice.call("getDoraStageRankings", args("days", 7));
                assertFalse(aliceStages.isError(), aliceStages.text());
                assertFalse(aliceStages.text().contains("old-package"), aliceStages.text());
                // rankings link to the job, so by default a detached row is never ranked, not even for an administrator
                ToolResult adminPipelines = admin.call("getDoraPipelineRankings", args("days", 7));
                assertFalse(adminPipelines.isError(), adminPipelines.text());
                assertFalse(adminPipelines.text().contains("old-app"), adminPipelines.text());

                ToolResult adminTrends = admin.call("getDoraTrends", args("job", detached, "days", 7));
                assertFalse(adminTrends.isError(), adminTrends.text());
                assertEquals(4, totalBuilds(adminTrends.data()));
                ToolResult aliceTrends = alice.call("getDoraTrends", args("job", detached, "days", 7));
                ToolResult missing = alice.call("getDoraTrends", args("job", "no-such-app", "days", 7));
                assertTrue(aliceTrends.isError(), aliceTrends.text());
                assertTrue(aliceTrends.text().contains(noSuchJob(detached)), aliceTrends.text());
                assertEquals(missing.text().replace("no-such-app", "?"), aliceTrends.text().replace(detached, "?"),
                        transport + ": a detached job looks missing to alice");
            }
        }
    }

    @Test
    void deletedJobsInTheRankingsAreAnsweredAsTheEndpointAnswersThem() throws Exception {
        DoraGlobalConfiguration.get().setShowDeletedPipelinesInRankings(true);
        for (Transport transport : Transport.values()) {
            for (String user : new String[] {"admin", "alice"}) {
                try (McpTestClient client = mcp(transport, user)) {
                    assertSameAsRest(client, user, "getDoraPipelineRankings", args("days", 7), transport + " " + user);
                    ToolResult result = client.call("getDoraPipelineRankings", args("days", 7));
                    assertEquals("admin".equals(user), result.text().contains(detached), transport + " " + user + ": " + result.text());
                }
            }
        }
    }

    @Test
    void theJobIsMatchedExactlyAndAJobSheMayNotReadLooksMissing() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient alice = mcp(transport, "alice"); McpTestClient admin = mcp(transport, "admin")) {
                ToolResult exact = alice.call("getDoraTrends", args("job", "open-app", "days", 7));
                assertFalse(exact.isError(), exact.text());
                assertEquals("open-app", exact.data().getString("job"));
                assertEquals(4, totalBuilds(exact.data()));

                ToolResult missing = alice.call("getDoraTrends", args("job", "no-such-app", "days", 7));
                ToolResult hidden = alice.call("getDoraTrends", args("job", "team/secret-app", "days", 7));
                ToolResult otherCase = alice.call("getDoraTrends", args("job", "OPEN-APP", "days", 7));
                assertTrue(missing.isError(), missing.text());
                assertTrue(missing.text().contains(noSuchJob("no-such-app")), missing.text());
                assertTrue(hidden.text().contains(noSuchJob("team/secret-app")), hidden.text());
                assertTrue(otherCase.text().contains(noSuchJob("OPEN-APP")), otherCase.text());
                String shape = missing.text().replace("no-such-app", "?");
                assertEquals(shape, hidden.text().replace("team/secret-app", "?"),
                        transport + ": no way to tell a hidden job from a missing one");
                assertEquals(shape, otherCase.text().replace("OPEN-APP", "?"), transport + ": names are matched exactly");
                assertEquals(404, rest("alice", "dora-api/trends?job=team/secret-app").getWebResponse().getStatusCode());

                ToolResult asAdmin = admin.call("getDoraTrends", args("job", "team/secret-app", "days", 7));
                assertFalse(asAdmin.isError(), asAdmin.text());
                assertEquals(4, totalBuilds(asAdmin.data()));
            }
        }
    }

    @Test
    void rangesAndLimitsAreReadAsTheEndpointsReadThem() throws Exception {
        JSONObject overLongTrends = args("days", 99999);
        JSONObject[] cases = {
            overLongTrends,
            args("days", 1),
            args("from", day(9), "to", day(2)),
            args("from", day(3), "to", day(-30)),
            args("days", 7, "tz", "Pacific/Kiritimati"),
            args("days", 7, "tz", "+05:30"),
            args("days", 7, "limit", 500),
        };
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                for (JSONObject c : cases) {
                    for (String tool : TOOLS.keySet()) {
                        if (c == overLongTrends && "getDoraTrends".equals(tool)) {
                            // 3650 days, more than the trends tool answers for
                            assertTrue(client.call(tool, c).isError(), transport.toString());
                            continue;
                        }
                        assertSameAsRest(client, "admin", tool, c, transport.toString());
                    }
                }
                assertEquals(8, client.call("getDoraTrends", args("from", day(9), "to", day(2), "tz", "UTC")).data().getInt("period_days"));
                assertEquals("+05:30", client.call("getDoraOverview", args("days", 7, "tz", "+05:30")).data().getString("time_zone"));
                assertEquals(100, client.call("getDoraStageRankings", args("days", 7, "limit", 500)).data().getInt("limit"));
            }
        }
    }

    @Test
    void whatAnEndpointRefusesEveryToolRefusesWithTheSameText() throws Exception {
        JSONObject[] refused = {
            args("days", 0),
            args("days", -5),
            args("from", day(2), "to", day(9)),
            args("from", day(-2), "to", day(-5)),
            args("from", day(3)),
            args("from", day(3), "to", "30-11-2026"),
            args("days", 7, "tz", "Not/AZone"),
            args("days", 7, "tz", "IST"),
            args("days", 7, "tz", "utc"),
            args("days", 7, "tz", "<b>x</b>\nnext"),
            args("days", 7, "limit", 0),
            args("days", 7, "limit", -3),
        };
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                for (JSONObject c : refused) {
                    for (String tool : TOOLS.keySet()) {
                        if (c.has("limit") && !tool.contains("Rankings")) {
                            continue;
                        }
                        Page page = rest("admin", path(tool, c));
                        assertEquals(400, page.getWebResponse().getStatusCode(), path(tool, c));
                        JSONObject error = JSONObject.fromObject(page.getWebResponse().getContentAsString());
                        ToolResult result = client.call(tool, c);
                        String label = transport + " " + tool + " " + c + ": " + result.text();
                        assertTrue(result.isError(), label);
                        // the tool error is JSON with the exception's message in it
                        String message = JSONObject.fromObject(result.text()).getString("message");
                        assertEquals("BadParameterException: " + error.getString("error"), message, label);
                        // the message starts with the parameter it is about
                        assertTrue(error.getString("error").startsWith(error.getString("parameter") + " ")
                                || error.getString("error").startsWith(error.getString("parameter") + ","), label);
                        assertFalse(result.text().contains("<b>") || result.text().contains("period_days"), label);
                    }
                }
            }
        }
    }

    @Test
    void aRangeGivenOnlyInPartIsAnError() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                for (JSONObject c : new JSONObject[] {args("from", day(3)), args("to", day(3)), args("from", day(3), "to", "03/02/2026")}) {
                    for (String tool : TOOLS.keySet()) {
                        ToolResult result = client.call(tool, c);
                        assertTrue(result.isError(), transport + " " + tool + " " + c + ": " + result.text());
                        assertTrue(result.text().contains("from and to must both be dates, as YYYY-MM-DD"), result.text());
                        assertEquals(400, rest("admin", path(tool, c)).getWebResponse().getStatusCode(), path(tool, c));
                    }
                }
            }
        }
    }

    @Test
    void aDayWithNothingToMeasureIsNull() throws Exception {
        // well before the seeded builds, so every day of the range has nothing to measure
        JSONObject quiet = args("from", day(300), "to", day(298), "tz", "UTC");
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                ToolResult result = client.call("getDoraTrends", quiet);
                assertFalse(result.isError(), transport + ": " + result.text());
                JSONArray points = result.data().getJSONArray("trends");
                assertEquals(3, points.size());
                for (int i = 0; i < points.size(); i++) {
                    JSONObject point = points.getJSONObject(i);
                    assertEquals(0, point.getInt("total_builds"));
                    for (String metric : new String[] {"change_failure_rate", "lead_time_ms", "restore_time_ms"}) {
                        assertTrue(point.has(metric), transport + " keeps " + metric);
                        assertTrue(point.get(metric) instanceof net.sf.json.JSONNull, transport + " " + metric + " is null");
                    }
                }
                assertTrue(result.text().contains("\"lead_time_ms\":null"), result.text());
                assertSameAsRest(client, "admin", "getDoraTrends", quiet, transport.toString());
                for (int i = 0; i < points.size(); i++) {
                    assertTrue(points.getJSONObject(i).get("avg_duration_ms") instanceof net.sf.json.JSONNull, transport.toString());
                }
                // the overview of the same days has nothing to rate, so every raw_value is null
                ToolResult overview = client.call("getDoraOverview", quiet);
                assertFalse(overview.isError(), overview.text());
                for (String metric : new String[] {"deployment_frequency", "lead_time", "mttr", "change_failure_rate"}) {
                    JSONObject m = overview.data().getJSONObject(metric);
                    assertEquals("N/A", m.getString("value"), transport + " " + metric);
                    assertTrue(m.get("raw_value") instanceof net.sf.json.JSONNull, transport + " " + metric + " " + m);
                }
                assertTrue(overview.text().contains("\"raw_value\":null"), overview.text());
                assertSameAsRest(client, "admin", "getDoraOverview", quiet, transport.toString());
            }
        }
    }

    @Test
    void daysAndLimitAreNumbersAndAnythingElseIsRefused() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                for (String tool : TOOLS.keySet()) {
                    assertSameAsRest(client, "admin", tool, args("days", 7, "tz", "UTC"), transport.toString());
                    for (Object bad : new Object[] {"abc", "7d", 7.5, "7.5"}) {
                        assertRefused(client.callResponse(tool, args("days", bad)), transport + " " + tool + " days " + bad);
                    }
                }
                for (String tool : new String[] {"getDoraPipelineRankings", "getDoraStageRankings"}) {
                    assertSameAsRest(client, "admin", tool, args("days", 7, "limit", 2), transport.toString());
                    for (Object bad : new Object[] {"all", 2.5, "2.5"}) {
                        assertRefused(client.callResponse(tool, args("limit", bad)), transport + " " + tool + " limit " + bad);
                    }
                }
            }
        }
    }

    @Test
    void anAdministratorAlsoGetsNoSuchJobForANameThatMatchesNothing() throws Exception {
        j.createFreeStyleProject("new-app");
        for (Transport transport : Transport.values()) {
            try (McpTestClient admin = mcp(transport, "admin")) {
                // a missing name, another case, a folder, and the name a deleted job had
                for (String name : new String[] {"no-such-app", "OPEN-APP", "team", "old-app"}) {
                    ToolResult result = admin.call("getDoraTrends", args("job", name, "days", 7));
                    assertTrue(result.isError(), transport + " " + name + ": " + result.text());
                    // MCP Server 0.245 hides most exception messages, so the type must be IllegalArgumentException to show this one.
                    String message = JSONObject.fromObject(result.text()).getString("message");
                    assertEquals("IllegalArgumentException: " + noSuchJob(name), message, result.text());
                    assertFalse(result.text().contains("period_days"), result.text());
                }
                ToolResult fresh = admin.call("getDoraTrends", args("job", "new-app", "days", 7));
                assertFalse(fresh.isError(), fresh.text());
                assertEquals(0, totalBuilds(fresh.data()));
                ToolResult history = admin.call("getDoraTrends", args("job", detached, "days", 7));
                assertFalse(history.isError(), history.text());
                assertEquals(4, totalBuilds(history.data()));
            }
        }
        // the endpoint is unchanged, and still answers an administrator for any name
        assertEquals(200, rest("admin", "dora-api/trends?days=7&job=no-such-app").getWebResponse().getStatusCode());
    }

    @Test
    void trendsStopAtAYearButTheOtherToolsDoNot() throws Exception {
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "admin")) {
                ToolResult year = client.call("getDoraTrends", args("days", 366, "tz", "UTC"));
                assertFalse(year.isError(), year.text());
                assertEquals(366, year.data().getInt("period_days"));
                assertSameAsRest(client, "admin", "getDoraTrends", args("from", day(365), "to", day(0), "tz", "UTC"), transport.toString());
                for (JSONObject longer : new JSONObject[] {args("days", 367), args("days", 3650),
                        args("from", day(366), "to", day(0), "tz", "UTC"), args("job", "open-app", "days", 400)}) {
                    ToolResult result = client.call("getDoraTrends", longer);
                    assertTrue(result.isError(), transport + " " + longer + ": " + result.text());
                    assertTrue(result.text().contains("getDoraTrends covers at most 366 days"), result.text());
                    assertTrue(result.text().contains("with from and to"), result.text());
                    assertFalse(result.text().contains("period_days"), result.text());
                }
                for (String tool : new String[] {"getDoraOverview", "getDoraPipelineRankings", "getDoraStageRankings"}) {
                    assertSameAsRest(client, "admin", tool, args("days", 400), transport.toString());
                }
            }
        }
        assertEquals(200, rest("admin", "dora-api/trends?days=400").getWebResponse().getStatusCode());
    }

    @Test
    void longStageNamesAreCutInTheToolsOnly() throws Exception {
        for (Transport transport : Transport.values()) {
            for (String user : new String[] {"admin", "alice"}) {
                try (McpTestClient client = mcp(transport, user)) {
                    ToolResult result = client.call("getDoraStageRankings", args("days", 7, "limit", 20));
                    assertFalse(result.isError(), result.text());
                    String stages = result.data().toString();
                    assertTrue(stages.contains("\"" + LONG_STAGE.substring(0, 200) + "\u2026\""), transport + " " + user + ": " + stages);
                    assertTrue(stages.contains("\"" + "x".repeat(199) + "\uD83D\uDE00\u2026\""), transport + " " + user + ": " + stages);
                    assertTrue(stages.contains("\"" + EXACT_STAGE + "\""), transport + " " + user + ": " + stages);
                    assertFalse(stages.contains(LONG_STAGE) || stages.contains("tail"), transport + " " + user + ": " + stages);
                }
                String rest = restJson(user, "getDoraStageRankings", args("days", 7, "limit", 20));
                assertTrue(rest.contains(LONG_STAGE) && rest.contains("tail"), rest);
            }
        }
    }

    @Test
    void theTimeZoneDecidesTheDayOfABuild() throws Exception {
        // 11:00 UTC is already 01:00 the next day at UTC+14, whatever the time is now
        LocalDate day = LocalDate.now(ZoneOffset.UTC).minusDays(20);
        store.insertBuild("open-app", 10, day.atTime(11, 0).toInstant(ZoneOffset.UTC).toEpochMilli(),
                60_000L, "SUCCESS", "SCM", "main");
        for (Transport transport : Transport.values()) {
            try (McpTestClient client = mcp(transport, "alice")) {
                assertEquals(day.toString(), dayOfTheOneBuild(client, day, "UTC"), transport.toString());
                assertEquals(day.plusDays(1).toString(), dayOfTheOneBuild(client, day, "Pacific/Kiritimati"), transport.toString());
            }
        }
    }

    private String dayOfTheOneBuild(McpTestClient client, LocalDate day, String tz) throws Exception {
        JSONObject range = args("job", "open-app", "from", day.minusDays(1).toString(), "to", day.plusDays(2).toString(), "tz", tz);
        assertSameAsRest(client, "alice", "getDoraTrends", range, tz);
        JSONArray points = client.call("getDoraTrends", range).data().getJSONArray("trends");
        String found = null;
        for (int i = 0; i < points.size(); i++) {
            if (points.getJSONObject(i).getInt("total_builds") > 0) {
                assertNull(found, tz + ": one build on one day " + points);
                assertEquals(1, points.getJSONObject(i).getInt("total_builds"), tz);
                found = points.getJSONObject(i).getString("date");
            }
        }
        assertNotNull(found, tz + ": " + points);
        return found;
    }
}
