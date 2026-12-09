package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.TopLevelItem;
import hudson.model.TopLevelItemDescriptor;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker.RankedPipeline;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.ToolResult;
import io.jenkins.plugins.dorametrics.ui.McpTestClient.Transport;
import jenkins.model.Jenkins;
import jenkins.security.ApiTokenProperty;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A job reached by name needs Item/Read on the job itself, whatever its folder does.
 * MockFolder hands out every child, so it stands for a folder that does not filter.
 * {@link FilteringFolder} filters as Jenkins and the Folders plugin do, and must answer as before.
 * alice may read both folders and their "app" job, not their "hid" job. carol may read both
 * folders and only discover their "hid" job.
 */
@WithJenkins
class JobReadPermissionTest {

    /** Checks Item/Read on its children as the Folders plugin's folders do. */
    public static final class FilteringFolder extends MockFolder {

        FilteringFolder(ItemGroup<?> parent, String name) {
            super(parent, name);
        }

        @Override
        public Collection<TopLevelItem> getItems() {
            List<TopLevelItem> readable = new ArrayList<>();
            for (TopLevelItem item : super.getItems()) {
                if (item.hasPermission(Item.READ)) {
                    readable.add(item);
                }
            }
            return readable;
        }

        @Override
        public TopLevelItem getItem(String name) {
            TopLevelItem item = super.getItem(name);
            if (item == null || item.hasPermission(Item.READ)) {
                return item;
            }
            if (item.hasPermission(Item.DISCOVER)) {
                throw new AccessDeniedException("Please login to access job " + name);
            }
            return null;
        }

        @TestExtension
        public static final class DescriptorImpl extends TopLevelItemDescriptor {
            @Override
            public TopLevelItem newInstance(ItemGroup parent, String name) {
                return new FilteringFolder(parent, name);
            }
        }
    }

    private static final String[] FOLDERS = {"loose", "strict"};

    private JenkinsRule j;
    private MetricsStore store;
    private final Map<String, String> tokens = new HashMap<>();

    @BeforeEach
    void setUp(JenkinsRule rule, @TempDir Path dir) throws Exception {
        j = rule;
        MetricsStore.setInstance(TestStores.at(dir));
        store = MetricsStore.getInstance();
        MockFolder loose = j.createFolder("loose");
        FilteringFolder strict = j.jenkins.createProject(FilteringFolder.class, "strict");
        for (MockFolder folder : new MockFolder[] {loose, strict}) {
            folder.createProject(FreeStyleProject.class, "app");
            folder.createProject(FreeStyleProject.class, "hid");
        }
        long now = System.currentTimeMillis();
        for (String folder : FOLDERS) {
            for (int i = 1; i <= 2; i++) {
                long id = store.insertBuild(folder + "/app", i, now - 3_600_000L - i * 60_000L, 1000, "SUCCESS", "USER", "app-branch");
                store.insertStage(id, "app-stage", 500, "SUCCESS");
            }
            for (int i = 1; i <= 3; i++) {
                long id = store.insertBuild(folder + "/hid", i, now - 3_600_000L - i * 60_000L, 1000, "SUCCESS", "USER", "hid-branch");
                store.insertStage(id, "hid-stage", 500, "SUCCESS");
            }
        }

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice", "carol")
                .grant(Item.READ).onPaths("loose", "strict", "loose/app", "strict/app").to("alice", "carol")
                .grant(Item.DISCOVER).onPaths("loose/hid", "strict/hid").to("carol"));
        for (String user : new String[] {"admin", "alice", "carol"}) {
            tokens.put(user, User.getById(user, true).getProperty(ApiTokenProperty.class).generateNewToken("t").plainValue);
        }
    }

    @AfterEach
    void tearDown() {
        MetricsStore.setInstance(null);
    }

    @Test
    void aJobTheUserMayNotReadIsNotFoundInAFolderThatDoesNotFilter() throws Exception {
        assertTrends("loose");
    }

    @Test
    void aJobTheUserMayNotReadIsNotFoundInAFolderThatFilters() throws Exception {
        assertTrends("strict");
    }

    @Test
    void theMcpTrendsToolFindsNoJobTheUserMayNotReadInAFolderThatDoesNotFilter() throws Exception {
        assertMcpTrends("loose");
    }

    @Test
    void theMcpTrendsToolFindsNoJobTheUserMayNotReadInAFolderThatFilters() throws Exception {
        assertMcpTrends("strict");
    }

    @Test
    void rankingRowsNeedItemReadOnTheJob() {
        for (String folder : FOLDERS) {
            List<RankedPipeline> rows = List.of(new RankedPipeline(folder + "/app", 1, "1s", 2),
                    new RankedPipeline(folder + "/hid", 1, "1s", 3));
            for (String user : new String[] {"alice", "carol"}) {
                try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
                    assertEquals(List.of(folder + "/app"), names(DoraApiAction.filterVisible(rows, j.jenkins)), user + " " + folder);
                    assertTrue(JobVisibility.canRead(folder + "/app"), user + " " + folder);
                    assertFalse(JobVisibility.canRead(folder + "/hid"), user + " " + folder);
                }
            }
            try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
                assertEquals(List.of(folder + "/app", folder + "/hid"), names(DoraApiAction.filterVisible(rows, j.jenkins)), folder);
            }
        }
    }

    private void assertTrends(String folder) throws Exception {
        assertEquals(3, trendsTotal(get("admin", trends(folder + "/hid"))), "admin " + folder);
        for (String user : new String[] {"alice", "carol"}) {
            assertEquals(2, trendsTotal(get(user, trends(folder + "/app"))), user + " " + folder);
            Page hidden = get(user, trends(folder + "/hid"));
            Page missing = get(user, trends(folder + "/nope"));
            assertEquals(404, missing.getWebResponse().getStatusCode(), user + " " + folder);
            assertEquals(404, hidden.getWebResponse().getStatusCode(), user + " " + folder + "/hid");
            assertEquals(missing.getWebResponse().getContentAsString(), hidden.getWebResponse().getContentAsString(),
                    user + " " + folder + ": a job the user may not read looks missing");
        }
    }

    private void assertMcpTrends(String folder) throws Exception {
        try (McpTestClient admin = mcp("admin")) {
            ToolResult r = admin.call("getDoraTrends", args(folder + "/hid"));
            assertFalse(r.isError(), r.text());
            assertEquals(3, total(r.data()), folder);
        }
        for (String user : new String[] {"alice", "carol"}) {
            try (McpTestClient client = mcp(user)) {
                ToolResult app = client.call("getDoraTrends", args(folder + "/app"));
                assertFalse(app.isError(), app.text());
                assertEquals(2, total(app.data()), user + " " + folder);
                ToolResult hidden = client.call("getDoraTrends", args(folder + "/hid"));
                ToolResult missing = client.call("getDoraTrends", args(folder + "/nope"));
                assertTrue(missing.isError(), missing.text());
                assertTrue(hidden.isError(), user + " " + folder + "/hid: " + hidden.text());
                assertEquals(missing.text().replace(folder + "/nope", "?"), hidden.text().replace(folder + "/hid", "?"),
                        user + " " + folder + ": a job the user may not read looks missing");
                for (String tool : new String[] {"getDoraOverview", "getDoraPipelineRankings", "getDoraStageRankings", "getDoraTrends"}) {
                    ToolResult r = client.call(tool, new JSONObject().element("days", 7));
                    assertFalse(r.isError(), tool + ": " + r.text());
                    for (String marker : new String[] {"/hid", "hid-stage", "hid-branch"}) {
                        assertFalse(r.text().contains(marker), user + " " + tool + ": " + r.text());
                    }
                }
            }
        }
    }

    private static String trends(String job) {
        return "dora-api/trends?days=7&job=" + URLEncoder.encode(job, StandardCharsets.UTF_8);
    }

    private static JSONObject args(String job) {
        return new JSONObject().element("days", 7).element("job", job);
    }

    private static int trendsTotal(Page page) {
        assertEquals(200, page.getWebResponse().getStatusCode(), page.getUrl().toString());
        return total(JSONObject.fromObject(page.getWebResponse().getContentAsString()));
    }

    private static int total(JSONObject trends) {
        int total = 0;
        for (Object point : trends.getJSONArray("trends")) {
            total += ((JSONObject) point).getInt("total_builds");
        }
        return total;
    }

    private static List<String> names(List<RankedPipeline> rows) {
        List<String> names = new ArrayList<>();
        for (RankedPipeline row : rows) {
            names.add(row.jobName);
        }
        return names;
    }

    private Page get(String user, String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.withBasicCredentials(user, tokens.get(user));
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc.goTo(path, null);
    }

    private McpTestClient mcp(String user) throws Exception {
        return McpTestClient.open(Transport.STREAMABLE, j.getURL(), user, tokens.get(user));
    }
}
