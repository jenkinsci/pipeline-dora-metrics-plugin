package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A job the settings leave out has nothing to show, so it gets no DORA tab of zeros. */
@WithJenkins
class JobTabTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void onlyTrackedJobsHaveTheTab() throws Exception {
        DoraGlobalConfiguration.get().setExcludedJobPattern("scratch-.*");
        FreeStyleProject tracked = j.createFreeStyleProject("app");
        FreeStyleProject excluded = j.createFreeStyleProject("scratch-test");

        assertNotNull(tracked.getAction(JobMetricsAction.class));
        assertNull(excluded.getAction(JobMetricsAction.class));
    }

    @Test
    void theTabSaysHowManyDaysItCovers() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        JobMetricsAction tab = app.getAction(JobMetricsAction.class);
        assertEquals("Last 30 days", tab.getPeriodLabel());

        DoraGlobalConfiguration.get().setRetentionDays(10);
        assertEquals("Last 10 days", tab.getPeriodLabel());
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        String page = wc.getPage(app, "dora-metrics").asNormalizedText();
        assertTrue(page.contains("app | Last 10 days"), page);

        DoraGlobalConfiguration.get().setRetentionDays(1);
        assertEquals("Last day", tab.getPeriodLabel());
    }

    @Test
    void theTabsLeadTimeIsTheOverviewsWithOnlyThatJob() throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        String name = "app (v1.2)+";
        FreeStyleProject app = j.createFreeStyleProject(name);
        long hour = 3_600_000L;
        long now = System.currentTimeMillis();
        long first = store.insertBuild(name, 1, now - 50 * hour, hour, "FAILURE", "SCM", "main");
        store.insertCommit(first, "c1", null, now - 60 * hour);
        long second = store.insertBuild(name, 2, now - 40 * hour, hour, "SUCCESS", "SCM", "main");
        store.insertCommit(second, "c2", null, now - 45 * hour);
        // a name the pattern would match unquoted, with a longer lead time
        long other = store.insertBuild("app v1x2v1y2", 1, now - 30 * hour, hour, "SUCCESS", "SCM", "main");
        store.insertCommit(other, "c3", null, now - 200 * hour);

        DoraCalculator.DoraMetric tab = app.getAction(JobMetricsAction.class).getLeadTime();
        DoraCalculator.DoraMetric overview = new DoraCalculator(store, DoraGlobalConfiguration.get(),
                java.util.Set.of("app v1x2v1y2")).leadTimeForChanges(now - 30 * 24 * hour, now, ".*");

        assertEquals(21 * hour, overview.rawValue, 0.0);
        assertEquals(overview.rawValue, tab.rawValue, 0.0);
        assertEquals(overview.displayValue, tab.displayValue);
    }
}
