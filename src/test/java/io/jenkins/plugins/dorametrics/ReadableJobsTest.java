package io.jenkins.plugins.dorametrics;

import hudson.model.AbstractItem;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.Permission;
import io.jenkins.plugins.dorametrics.rankings.PipelineRanker;
import io.jenkins.plugins.dorametrics.store.FlakyNamesStore;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.StoreUnavailableException;
import io.jenkins.plugins.dorametrics.ui.DoraMcpTools;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.Page;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.Stapler;
import org.springframework.security.core.Authentication;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every figure covers only the jobs the user may read, worked out for each request from what
 * Jenkins lets the user read. alice may read only "visible". team/secret is hidden from her, and
 * so is the kept history of the deleted team/gone, which only administrators see.
 */
@WithJenkins
class ReadableJobsTest {

    private static final String SECRET_STAGE = "deploy-to-customer-x";
    private static final String GONE_STAGE = "gone-stage";
    private static final List<String> NOT_FOR_ALICE = List.of("team/secret", SECRET_STAGE, "release-x",
            "team/gone", GONE_STAGE, "gone-branch", "team/brand-new", "new-secret-stage");
    private static final List<String> SURFACES = List.of("dora-api/export?format=csv", "dora-api/export",
            "dora-api/stages", "dora-api/pipelines", "dora-api/overview", "dora-api/trends", "dora-metrics/");

    /** Runs a change at the next permission check on a job or folder, as if Jenkins made it then. */
    static final class ChangeDuringCheck extends MockAuthorizationStrategy {
        private transient volatile Runnable next;

        void onNextItemCheck(Runnable change) {
            next = change;
        }

        @Override
        public ACL getACL(Job<?, ?> job) {
            return withChange(super.getACL(job));
        }

        @Override
        public ACL getACL(AbstractItem item) {
            return withChange(super.getACL(item));
        }

        private ACL withChange(ACL acl) {
            return new ACL() {
                @Override
                public boolean hasPermission2(Authentication a, Permission p) {
                    Runnable change = next;
                    if (change != null) {
                        next = null;
                        change.run();
                    }
                    return acl.hasPermission2(a, p);
                }
            };
        }
    }

    private JenkinsRule j;
    private FlakyNamesStore store;
    private ChangeDuringCheck permissions;

    @TempDir
    Path dir;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        store = new FlakyNamesStore(dir);
        MetricsStore.setInstance(store);
        DoraGlobalConfiguration.get().setShowDeletedPipelinesInRankings(true);

        j.createFreeStyleProject("visible");
        MockFolder team = j.createFolder("team");
        team.createProject(FreeStyleProject.class, "secret");
        FreeStyleProject gone = team.createProject(FreeStyleProject.class, "gone");

        long now = System.currentTimeMillis();
        for (int i = 1; i <= 3; i++) {
            long id = store.insertBuild("visible", i, now - i * 60_000L, 5000, "SUCCESS", "USER", "main");
            store.insertStage(id, "unit-tests", 1000, "SUCCESS");
            long sid = store.insertBuild("team/secret", i, now - i * 60_000L, 9000,
                    i == 2 ? "FAILURE" : "SUCCESS", "USER", "release-x");
            store.insertStage(sid, SECRET_STAGE, 8000, i == 2 ? "FAILURE" : "SUCCESS");
            long gid = store.insertBuild("team/gone", i, now - i * 60_000L, 7000,
                    i == 3 ? "FAILURE" : "SUCCESS", "USER", "gone-branch");
            store.insertStage(gid, GONE_STAGE, 6000, i == 3 ? "FAILURE" : "SUCCESS");
        }
        // its history stays under team/gone@deleted-<time>
        gone.delete();
        assertTrue(store.getAllJobNames().stream().anyMatch(n -> n.startsWith("team/gone" + MetricsStore.DELETED_MARKER)),
                store.getAllJobNames().toString());

        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        permissions = new ChangeDuringCheck();
        permissions.grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ, Item.READ).everywhere().to("reader")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ).onItems(j.jenkins.getItem("visible")).to("alice");
        j.jenkins.setAuthorizationStrategy(permissions);
    }

    private JenkinsRule.WebClient as(String user) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient().login(user);
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.getOptions().setJavaScriptEnabled(false);
        return wc;
    }

    private static List<String> notForAlice(String body) {
        return NOT_FOR_ALICE.stream().filter(body::contains).collect(Collectors.toList());
    }

    private static int totalBuilds(String trends) {
        int total = 0;
        for (Object day : JSONObject.fromObject(trends).getJSONArray("trends")) {
            total += ((JSONObject) day).getInt("total_builds");
        }
        return total;
    }

    /**
     * What alice was shown on every surface that she should not have been, one line per surface.
     * When job names cannot be read, the API answers 503 and the dashboard says so, with no figures.
     */
    private List<String> whatAliceSees(boolean namesFail) throws Exception {
        List<String> shown = new ArrayList<>();
        JenkinsRule.WebClient wc = as("alice");
        for (String path : SURFACES) {
            int failedBefore = store.failedNameReads();
            store.failNameReads(namesFail);
            Page page;
            try {
                page = wc.goTo(path, null);
            } finally {
                store.failNameReads(false);
            }
            String body = page.getWebResponse().getContentAsString();
            if (namesFail) {
                assertTrue(store.failedNameReads() > failedBefore, path + " read no job names");
                if (path.startsWith("dora-api/")) {
                    assertEquals(503, page.getWebResponse().getStatusCode(), path);
                    assertEquals(new JSONObject().element("error", StoreUnavailableException.MESSAGE).toString(), body, path);
                } else {
                    assertEquals(200, page.getWebResponse().getStatusCode(), path);
                    assertTrue(body.contains(StoreUnavailableException.MESSAGE), path);
                }
            } else {
                assertEquals(200, page.getWebResponse().getStatusCode(), path);
            }
            List<String> extra = new ArrayList<>(notForAlice(body));
            if (path.equals("dora-api/trends") && !namesFail && totalBuilds(body) != 3) {
                extra.add(totalBuilds(body) + " builds instead of her 3");
            }
            if (!extra.isEmpty()) {
                shown.add(path + " " + extra);
            }
        }
        return shown;
    }

    @Test
    void aUserSeesOnlyTheJobsTheyMayRead() throws Exception {
        assertEquals(List.of(), whatAliceSees(false));
    }

    @Test
    void whenJobNamesCannotBeReadAUserStillSeesOnlyTheJobsTheyMayRead() throws Exception {
        assertEquals(List.of(), whatAliceSees(true));
    }

    @Test
    void theMcpToolsFailRatherThanShowOtherJobsWhenJobNamesCannotBeRead() {
        List<String> shown = new ArrayList<>();
        try (ACLContext ignored = ACL.as2(User.getById("alice", true).impersonate2())) {
            DoraMcpTools tools = new DoraMcpTools();
            store.failNameReads(true);
            try {
                Map<String, Executable> calls = new LinkedHashMap<>();
                calls.put("getDoraOverview", () -> tools.getDoraOverview(30, null, null, null));
                calls.put("getDoraPipelineRankings", () -> tools.getDoraPipelineRankings(30, null, null, null, null));
                calls.put("getDoraStageRankings", () -> tools.getDoraStageRankings(30, null, null, null, null));
                calls.put("getDoraTrends", () -> tools.getDoraTrends(null, 30, null, null, null));
                calls.forEach((tool, call) -> {
                    StoreUnavailableException e = assertThrows(StoreUnavailableException.class, call, tool);
                    // the MCP Server plugin sends the innermost cause's message, so there must be none
                    assertNull(e.getCause(), tool);
                    List<String> extra = new ArrayList<>(notForAlice(e.getMessage()));
                    if (!extra.isEmpty()) {
                        shown.add(tool + " " + extra);
                    }
                });
                // one job of her own needs no job names, so it is answered, with her builds only
                String json = JSONObject.fromObject(tools.getDoraTrends("visible", 30, null, null, null)).toString();
                List<String> extra = new ArrayList<>(notForAlice(json));
                if (totalBuilds(json) != 3) {
                    extra.add(totalBuilds(json) + " builds instead of her 3");
                }
                if (!extra.isEmpty()) {
                    shown.add("getDoraTrends for her job " + extra);
                }
            } finally {
                store.failNameReads(false);
            }
        }
        assertTrue(store.failedNameReads() > 0, "the tools read no job names");
        assertEquals(List.of(), shown);
    }

    /** The answer alice gets with the change made while Jenkins works out which jobs she may read. */
    private String aliceGetsWithChange(String path, Runnable change) throws Exception {
        JenkinsRule.WebClient wc = as("alice");
        permissions.onNextItemCheck(change);
        Page page = wc.goTo(path, null);
        permissions.onNextItemCheck(null);
        assertEquals(200, page.getWebResponse().getStatusCode(), path);
        return page.getWebResponse().getContentAsString();
    }

    @Test
    void aJobRecordedForTheFirstTimeDuringARequestIsNotShownToAUserWhoMayNotReadIt() throws Exception {
        ((MockFolder) j.jenkins.getItem("team")).createProject(FreeStyleProject.class, "brand-new");
        String stages = aliceGetsWithChange("dora-api/stages", () -> {
            long id = store.insertBuild("team/brand-new", 1, System.currentTimeMillis() - 1000, 4000,
                    "SUCCESS", "USER", "main");
            store.insertStage(id, "new-secret-stage", 3000, "SUCCESS");
        });
        assertTrue(store.getAllJobNames().contains("team/brand-new"), "the change was made");
        assertEquals(List.of(), notForAlice(stages), stages);
    }

    @Test
    void aJobDeletedDuringARequestIsNotShownToAUserWhoMayNotReadIt() throws Exception {
        String csv = aliceGetsWithChange("dora-api/export?format=csv",
                () -> store.detachDeletedJob("team/secret", System.currentTimeMillis()));
        assertFalse(store.getAllJobNames().contains("team/secret"), "the change was made");
        assertEquals(List.of(), notForAlice(csv), csv);
    }

    @Test
    void aJobRenamedDuringARequestIsNotShownToAUserWhoMayNotReadIt() throws Exception {
        String stages = aliceGetsWithChange("dora-api/stages",
                () -> store.renameJob("team/secret", "team/secret-moved"));
        assertTrue(store.getAllJobNames().contains("team/secret-moved"), "the change was made");
        assertEquals(List.of(), notForAlice(stages), stages);
    }

    @Test
    void eachUserInARequestGetsTheJobsTheyMayRead() throws Exception {
        // the request itself is anonymous
        permissions.grant(Jenkins.READ).everywhere().toEveryone();
        List<String> stages = j.executeOnServer(() -> {
            assertNotNull(Stapler.getCurrentRequest2());
            long now = System.currentTimeMillis();
            List<String> seen = new ArrayList<>();
            for (String user : List.of("reader", "alice")) {
                try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
                    for (PipelineRanker.RankedStage s : new PipelineRanker(store).slowestStages(now - 86_400_000L, now, 10)) {
                        seen.add(user + " " + s.stageName);
                    }
                }
            }
            return seen;
        });
        assertTrue(stages.contains("reader " + SECRET_STAGE), stages.toString());
        assertEquals(List.of("alice unit-tests"),
                stages.stream().filter(s -> s.startsWith("alice ")).collect(Collectors.toList()));
    }

    @Test
    void pipelineRankingsKeepDeletedHistoryForAdministrators() throws Exception {
        String admin = as("admin").goTo("dora-api/pipelines", null).getWebResponse().getContentAsString();
        assertTrue(admin.contains("team/gone" + MetricsStore.DELETED_MARKER) && admin.contains("\"deleted\":true"), admin);
        String reader = as("reader").goTo("dora-api/pipelines", null).getWebResponse().getContentAsString();
        assertTrue(reader.contains("team/secret") && !reader.contains("team/gone"), reader);
        String alice = as("alice").goTo("dora-api/pipelines", null).getWebResponse().getContentAsString();
        assertEquals(List.of(), notForAlice(alice), alice);
    }
}
