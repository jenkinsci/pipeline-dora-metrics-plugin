package io.jenkins.plugins.dorametrics.ui;

import hudson.model.AbstractItem;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Items;
import hudson.model.Job;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.dorametrics.JobVisibility;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerResponse2;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An export is read in pages, and a user's jobs are named when it starts. A job the user may not
 * read that takes one of those names while the export runs, by a rename or a move, is left out
 * of the pages read after that. An administrator's export still has every build.
 */
@WithJenkins
class ExportJobRenamedMidwayTest {

    /** Every build's branch starts with this, so counting it counts the builds written. */
    private static final String BRANCH = "b-";

    private JenkinsRule j;
    private MetricsStore store;
    private MockFolder teamA;
    private FreeStyleProject app;
    private FreeStyleProject hidden;
    private FreeStyleProject elsewhere;

    @TempDir
    Path dir;

    /**
     * alice may read every job but the given ones, which keep that under any name or folder, as
     * a job with permissions of its own does. admin may do anything.
     */
    static final class AllButSomeJobs extends MockAuthorizationStrategy {
        private final transient List<Item> unreadable = new ArrayList<>();

        private boolean isUnreadable(Item item) {
            return unreadable.stream().anyMatch(i -> i == item);
        }

        private static final ACL ADMIN_ONLY = ACL.lambda2((a, p) -> ACL.SYSTEM2.equals(a) || "admin".equals(a.getName()));

        @Override
        public ACL getACL(Job<?, ?> job) {
            return isUnreadable(job) ? ADMIN_ONLY : super.getACL(job);
        }

        @Override
        public ACL getACL(AbstractItem item) {
            return isUnreadable(item) ? ADMIN_ONLY : super.getACL(item);
        }
    }

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        j = rule;
        store = TestStores.pagedBy(TestStores.at(dir), 10);
        MetricsStore.setInstance(store);
        // the jobs come first: creating a job detaches builds already recorded under its name
        teamA = j.createFolder("team-a");
        app = teamA.createProject(FreeStyleProject.class, "app");
        hidden = teamA.createProject(FreeStyleProject.class, "hidden");
        elsewhere = j.createFolder("team-b").createProject(FreeStyleProject.class, "app");
        long start = System.currentTimeMillis() - 3_600_000L;
        for (int i = 1; i <= 50; i++) {
            store.insertBuild("team-a/app", i, start + i * 3000L, 10, "SUCCESS", "SCM", "b-app");
            store.insertBuild("team-a/hidden", i, start + i * 3000L + 1000L, 10, "SUCCESS", "SCM", "b-hidden-secret");
            store.insertBuild("team-b/app", i, start + i * 3000L + 2000L, 10, "SUCCESS", "SCM", "b-moved-secret");
        }
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        AllButSomeJobs permissions = new AllButSomeJobs();
        permissions.grant(Jenkins.ADMINISTER).everywhere().to("admin");
        permissions.grant(Jenkins.READ, Item.READ).everywhere().to("alice");
        permissions.unreadable.add(hidden);
        permissions.unreadable.add(elsewhere);
        j.jenkins.setAuthorizationStrategy(permissions);
    }

    @FunctionalInterface
    private interface Change {
        void run() throws IOException;
    }

    /** The answer so far, and a change made once the given number of builds have been written. */
    private static final class ChangeAfter extends Writer {
        final StringBuilder text = new StringBuilder();
        private final int builds;
        private final Change change;
        private int written;
        private int searchFrom;
        boolean changed;

        ChangeAfter(int builds, Change change) {
            this.builds = builds;
            this.change = change;
        }

        @Override
        public void write(char[] chars, int offset, int length) throws IOException {
            text.append(chars, offset, length);
            for (int at = text.indexOf(BRANCH, searchFrom); at >= 0; at = text.indexOf(BRANCH, searchFrom)) {
                written++;
                searchFrom = at + BRANCH.length();
            }
            if (!changed && written >= builds) {
                changed = true;
                try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                    change.run();
                }
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    /** The export as the user, through the action's own answer, written into {@code out}. */
    private static void export(String user, String format, ChangeAfter out) throws Exception {
        PrintWriter writer = new PrintWriter(out);
        StaplerResponse2 rsp = (StaplerResponse2) Proxy.newProxyInstance(StaplerResponse2.class.getClassLoader(),
                new Class<?>[] {StaplerResponse2.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getWriter":
                            return writer;
                        case "setContentType":
                        case "setHeader":
                        case "setStatus":
                            return null;
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "response";
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
        try (ACLContext ignored = ACL.as2(User.getById(user, true).impersonate2())) {
            new DoraApiAction().doExport("30", format, null, null, null).generateResponse(null, rsp, null);
        }
        assertTrue(out.changed, "the change was made while the export ran");
    }

    private void renameHiddenIntoApp() throws IOException {
        app.renameTo("app-old");
        hidden.renameTo("app");
    }

    private void moveElsewhereIntoApp() throws IOException {
        app.renameTo("app-old");
        Items.move(elsewhere, teamA);
    }

    /** Branch and build number of every CSV row. */
    private static List<String> csvRows(String csv) {
        List<String> rows = new ArrayList<>();
        String[] lines = csv.split("\n");
        assertEquals("job_name,build_number,timestamp,duration_ms,result,trigger_type,branch", lines[0]);
        for (int i = 1; i < lines.length; i++) {
            String[] cells = lines[i].split(",");
            rows.add(cells[6] + " #" + cells[1]);
        }
        return rows;
    }

    private static List<String> appBuilds(int upTo) {
        List<String> rows = new ArrayList<>();
        for (int i = 1; i <= upTo; i++) {
            rows.add("b-app #" + i);
        }
        return rows;
    }

    /** As the user sees it now: the job under the name is the one alice may not read. */
    private void assertTheNameNowHoldsAJobAliceMayNotRead(FreeStyleProject now) {
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            assertSame(now, j.jenkins.getItemByFullName("team-a/app"));
        }
        try (ACLContext ignored = ACL.as2(User.getById("alice", true).impersonate2())) {
            assertFalse(JobVisibility.canRead("team-a/app"));
        }
    }

    @Test
    void aJobRenamedIntoTheScopeIsLeftOutOfTheLaterPages() throws Exception {
        // 15 builds in, the second page of ten is being written
        ChangeAfter out = new ChangeAfter(15, this::renameHiddenIntoApp);
        export("alice", "csv", out);
        assertTheNameNowHoldsAJobAliceMayNotRead(hidden);
        String csv = out.text.toString();
        assertFalse(csv.contains("secret"), csv);
        assertEquals(appBuilds(20), csvRows(csv));
    }

    @Test
    void aJobMovedIntoTheScopeIsLeftOutOfTheLaterPages() throws Exception {
        ChangeAfter out = new ChangeAfter(15, this::moveElsewhereIntoApp);
        export("alice", "json", out);
        assertTheNameNowHoldsAJobAliceMayNotRead(elsewhere);
        String json = out.text.toString();
        assertFalse(json.contains("secret"), json);
        JSONArray builds = JSONObject.fromObject(json).getJSONArray("builds");
        List<String> rows = new ArrayList<>();
        for (int i = 0; i < builds.size(); i++) {
            JSONObject b = builds.getJSONObject(i);
            assertEquals("team-a/app", b.getString("job"));
            rows.add(b.getString("branch") + " #" + b.getInt("build"));
        }
        assertEquals(appBuilds(20), rows);
    }

    @Test
    void anAdministratorStillGetsEveryBuild() throws Exception {
        ChangeAfter out = new ChangeAfter(15, this::renameHiddenIntoApp);
        export("admin", "csv", out);
        List<String> rows = csvRows(out.text.toString());
        Map<String, Integer> perBranch = new HashMap<>();
        for (String row : rows) {
            perBranch.merge(row.substring(0, row.indexOf(' ')), 1, Integer::sum);
        }
        assertEquals(150, rows.size());
        assertEquals(150, rows.stream().distinct().count());
        assertEquals(Map.of("b-app", 50, "b-hidden-secret", 50, "b-moved-secret", 50), perBranch);
    }
}
