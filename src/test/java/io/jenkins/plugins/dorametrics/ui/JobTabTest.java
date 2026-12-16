package io.jenkins.plugins.dorametrics.ui;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.TestStores;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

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

    /**
     * The tab names its four cards as the dashboard does, under the same two groups, each a
     * region named by its heading. The tab's title is an h2, so the group headings are h3, as
     * Stage Breakdown is.
     */
    @Test
    void theTabNamesItsCardsAsTheDashboardDoesUnderTheSameGroups() throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setJavaScriptEnabled(false);
        HtmlPage tab = wc.getPage(app, "dora-metrics");
        DomElement row = (DomElement) tab.querySelectorAll(".dora-cards").get(1);
        assertEquals(List.of("Throughput: Deployment Frequency, Change Lead Time, Failed Deployment Recovery Time",
                "Instability: Change Fail Rate"), CardGroups.of(tab, row, "h3"));
        List<String> outline = new ArrayList<>();
        for (Object heading : tab.getByXPath("//div[@class='job-dora']//*[self::h1 or self::h2 or self::h3 or self::h4]")) {
            outline.add(((DomElement) heading).getTagName() + " " + ((DomElement) heading).getTextContent().trim());
        }
        assertEquals(List.of("h2 DORA Metrics", "h3 Throughput", "h3 Instability", "h3 Stage Breakdown"), outline);
    }

    /** A card the database cannot fill shows N/A under the same name. */
    @Test
    void aCardTheDatabaseCannotReadKeepsItsName(@TempDir Path dir) throws Exception {
        FreeStyleProject app = j.createFreeStyleProject("app");
        byte[] noise = new byte[8192];
        new Random(42).nextBytes(noise);
        Files.write(dir.resolve("metrics.db"), noise);
        MetricsStore.setInstance(TestStores.at(dir));
        try {
            JobMetricsAction tab = app.getAction(JobMetricsAction.class);
            Map<String, DoraCalculator.DoraMetric> cards = new LinkedHashMap<>();
            cards.put("Deployment Frequency", tab.getDeploymentFrequency());
            cards.put("Change Lead Time", tab.getLeadTime());
            cards.put("Failed Deployment Recovery Time", tab.getMedianTimeToRestore());
            cards.put("Change Fail Rate", tab.getChangeFailureRate());
            assertNotNull(tab.getStoreProblem(), "the database could not be read");
            cards.forEach((name, card) -> {
                assertEquals(name, card.name);
                assertEquals("N/A", card.displayValue, name);
                assertEquals(DoraCalculator.DoraBand.NONE, card.band, name);
            });
        } finally {
            MetricsStore.setInstance(null);
        }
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

    @Test
    void theTabCountsAndTimesTheJobsBuildsOfThirtyDays() throws Exception {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        FreeStyleProject app = j.createFreeStyleProject("app");
        long second = 1000L;
        long day = 86_400_000L;
        long now = System.currentTimeMillis();
        // left out: the same job 31 days ago, and another job whose name starts the same
        store.insertBuild("app", 1, now - 31 * day, 3 * 3600 * second, "SUCCESS", "SCM", "main");
        store.insertBuild("app-blue", 1, now - 5 * day, 2 * 3600 * second, "FAILURE", "SCM", "main");
        store.insertBuild("app", 2, now - 10 * day, 60 * second, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 3, now - 9 * day, 95 * second, "SUCCESS", "SCM", "main");
        store.insertBuild("app", 4, now - 8 * day, 150 * second, "FAILURE", "SCM", "main");
        store.insertBuild("app", 5, now - 7 * day, 270 * second, "UNSTABLE", "SCM", "main");
        store.insertBuild("app", 6, now - 6 * day, 360 * second, "ABORTED", "SCM", "main");

        JobMetricsAction tab = app.getAction(JobMetricsAction.class);
        assertEquals(5, tab.getTotalBuilds(), "every build of the 30 days, whatever its result");
        assertEquals(2, tab.getSuccessfulBuilds());
        assertEquals(1, tab.getFailedBuilds(), "unstable and aborted are not failures");
        assertEquals("3m 7s", tab.getAvgDurationFormatted(), "935 s over 5 builds");
    }
}
