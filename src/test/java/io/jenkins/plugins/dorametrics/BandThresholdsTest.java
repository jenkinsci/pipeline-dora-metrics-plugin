package io.jenkins.plugins.dorametrics;

import hudson.util.FormValidation;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.htmlunit.html.DomElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The default bands follow the 2024 DORA report, the form accepts the fractional deploy
 * frequency thresholds it ships with, and an untouched install does not show them as edited.
 * Every threshold field is checked, a time too long to count is capped when saved, and the
 * largest time allowed is saved as it is.
 */
@WithJenkins
class BandThresholdsTest {

    private static final long HOUR = 3600;
    private static final long DAY = 24 * HOUR;

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void leadTimeDefaultsFollowTheDoraBands() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals(DAY, config.getLtEliteSeconds(), "Elite is under a day");
        assertEquals(7 * DAY, config.getLtHighSeconds(), "High is under a week");
        assertEquals(30 * DAY, config.getLtMediumSeconds(), "Medium is under a month");
    }

    @Test
    void leadTimeIsBandedLikeDoraReportsIt() {
        assertEquals(DoraBand.ELITE, leadTimeBand(12 * HOUR));
        assertEquals(DoraBand.HIGH, leadTimeBand(3 * DAY));
        assertEquals(DoraBand.MEDIUM, leadTimeBand(14 * DAY));
        assertEquals(DoraBand.LOW, leadTimeBand(60 * DAY));
    }

    private DoraBand leadTimeBand(long leadTimeSeconds) {
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        long id = store.insertBuild("app", 1, now - 1000, 0, "SUCCESS", "SCM", "main");
        store.insertCommit(id, "abc", "dev", now - 1000 - leadTimeSeconds * 1000);
        return new DoraCalculator(store, DoraGlobalConfiguration.get(), Collections.emptySet())
                .leadTimeForChanges(now - 90 * DAY * 1000, now, ".*").band;
    }

    @Test
    void savedOldDefaultsMoveToTheDoraBands() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setLtEliteSeconds(3600);
        config.setLtHighSeconds(86400);
        config.setLtMediumSeconds(604800);
        config.save();

        DoraGlobalConfiguration reloaded = new DoraGlobalConfiguration();
        assertEquals(DAY, reloaded.getLtEliteSeconds());
        assertEquals(7 * DAY, reloaded.getLtHighSeconds());
        assertEquals(30 * DAY, reloaded.getLtMediumSeconds());
    }

    @Test
    void leadTimeBandsSomeoneChangedAreKept() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setLtEliteSeconds(3600);
        config.setLtHighSeconds(2 * DAY);
        config.setLtMediumSeconds(604800);
        config.save();

        DoraGlobalConfiguration reloaded = new DoraGlobalConfiguration();
        assertEquals(3600, reloaded.getLtEliteSeconds());
        assertEquals(2 * DAY, reloaded.getLtHighSeconds());
        assertEquals(604800, reloaded.getLtMediumSeconds());
    }

    @Test
    void anUntouchedInstallDoesNotShowTheThresholdsAsEdited() throws Exception {
        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).goTo("configure");
        for (DomElement info : page.getElementsByTagName("div")) {
            if (info.getAttribute("class").contains("advanced-customized-fields-info")) {
                String fields = info.getAttribute("data-customized-fields");
                assertFalse(fields.contains("Threshold")
                        || fields.contains("Seconds") || fields.contains("Percent"), "shown as edited: " + fields);
            }
        }
    }

    @Test
    void fractionalThresholdsCanBeEntered() throws Exception {
        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).goTo("configure");
        for (String field : new String[] {"dfEliteThreshold", "dfHighThreshold", "dfMediumThreshold",
                "cfrElitePercent", "cfrHighPercent", "cfrMediumPercent"}) {
            DomElement input = page.getElementsByName("_." + field).get(0);
            assertEquals("any", input.getAttribute("step"), field + " must accept decimals");
        }
    }

    @Test
    void aTimeTooLongToCountIsCappedWhenSavedFromTheSystemPage() throws Exception {
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        form.getInputByName("_.ltEliteSeconds").setValue("1e30");
        j.submit(form);
        assertEquals(Long.MAX_VALUE / 1000, DoraGlobalConfiguration.get().getLtEliteSeconds(),
                "the most seconds that can still be counted in milliseconds");
    }

    @Test
    void theMaximumTimeSurvivesAnUnchangedSaveOfTheSystemPage() throws Exception {
        long most = Long.MAX_VALUE / 1000;
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setLtMediumSeconds(most);
        config.setMttrMediumSeconds(most);
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(20)) {
            j.submit(form);
            assertEquals(List.of(), logs.getMessages(), "an unchanged save replaces nothing");
        }
        assertEquals(most, DoraGlobalConfiguration.get().getLtMediumSeconds());
        assertEquals(most, DoraGlobalConfiguration.get().getMttrMediumSeconds());
    }

    @Test
    void everyThresholdOnTheSystemPageIsChecked() throws Exception {
        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).goTo("configure");
        List<String> unchecked = new ArrayList<>();
        for (String field : new String[] {"dfEliteThreshold", "dfHighThreshold", "dfMediumThreshold",
                "ltEliteSeconds", "ltHighSeconds", "ltMediumSeconds", "mttrEliteSeconds", "mttrHighSeconds",
                "mttrMediumSeconds", "cfrElitePercent", "cfrHighPercent", "cfrMediumPercent"}) {
            DomElement input = page.getElementsByName("_." + field).get(0);
            if (!input.getAttribute("class").contains("validated")) unchecked.add(field);
        }
        assertEquals(List.of(), unchecked);
    }

    /** Each threshold is labelled with its metric's name, as the cards are. */
    @Test
    void theThresholdsAreLabelledWithDorasNames() throws Exception {
        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).goTo("configure");
        List<String> labels = new ArrayList<>();
        for (String field : new String[] {"dfEliteThreshold", "dfHighThreshold", "dfMediumThreshold",
                "ltEliteSeconds", "ltHighSeconds", "ltMediumSeconds", "mttrEliteSeconds", "mttrHighSeconds",
                "mttrMediumSeconds", "cfrElitePercent", "cfrHighPercent", "cfrMediumPercent"}) {
            DomElement label = page.getElementsByName("_." + field).get(0).getFirstByXPath(
                    "ancestor::div[contains(@class, 'jenkins-form-item')][1]/div[contains(@class, 'jenkins-form-label')]");
            labels.add(label.getTextContent().trim());
        }
        assertEquals(List.of("Deployment Frequency - Elite (deploys/day)", "Deployment Frequency - High (deploys/day)",
                "Deployment Frequency - Medium (deploys/day)", "Change Lead Time - Elite (seconds)",
                "Change Lead Time - High (seconds)", "Change Lead Time - Medium (seconds)",
                "Failed Deployment Recovery Time - Elite (seconds)", "Failed Deployment Recovery Time - High (seconds)",
                "Failed Deployment Recovery Time - Medium (seconds)", "Change Fail Rate - Elite (%)",
                "Change Fail Rate - High (%)", "Change Fail Rate - Medium (%)"), labels);
    }

    /** The thresholds say where their defaults come from, and link DORA's guide and reports. */
    @Test
    void theThresholdsSayWhereTheDefaultsComeFrom() throws Exception {
        HtmlPage page = j.createWebClient().withJavaScriptEnabled(false).goTo("configure");
        DomElement sources = page.getElementsByName("_.dfEliteThreshold").get(0).getFirstByXPath(
                "ancestor::div[contains(@class, 'advancedBody')][1]//div[@class='jenkins-form-description']");
        assertNotNull(sources, "a description in the thresholds block");
        String text = sources.getTextContent().replaceAll("\\s+", " ").trim();
        assertTrue(text.startsWith("The defaults come from the Elite, High and Medium clusters in DORA's 2023 report."), text);
        List<String> links = new ArrayList<>();
        for (Object a : sources.getByXPath(".//a")) {
            links.add(((DomElement) a).getAttribute("href"));
        }
        assertEquals(List.of("https://dora.dev/research/2023/dora-report/",
                "https://dora.dev/research/2025/dora-report/",
                "https://dora.dev/guides/dora-metrics/"), links);
    }

    /** A band order warning names the metric as the form labels it. */
    @Test
    void theBandOrderWarningsNameTheMetric() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals("Deployment Frequency bands go from most to fewest deploys a day: Elite, then High, then Medium.",
                config.doCheckDfHighThreshold("2", "1", "0.033").getMessage());
        assertEquals("Change Lead Time bands go from lowest to highest: Elite, then High, then Medium.",
                config.doCheckLtHighSeconds("3600", "86400", "2592000").getMessage());
        assertEquals("Failed Deployment Recovery Time bands go from lowest to highest: Elite, then High, then Medium.",
                config.doCheckMttrHighSeconds("99999999", "3600", "604800").getMessage());
        assertEquals("Change Fail Rate bands go from lowest to highest: Elite, then High, then Medium.",
                config.doCheckCfrHighPercent("20", "5", "15").getMessage());
    }

    @Test
    void bandsInTheWrongOrderAreFlagged() {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals(FormValidation.Kind.OK, config.doCheckDfHighThreshold("0.142", "1", "0.033").kind);
        assertEquals(FormValidation.Kind.WARNING, config.doCheckDfHighThreshold("2", "1", "0.033").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckLtHighSeconds("604800", "86400", "2592000").kind);
        assertEquals(FormValidation.Kind.WARNING, config.doCheckLtHighSeconds("3600", "86400", "2592000").kind);
        assertEquals(FormValidation.Kind.WARNING, config.doCheckMttrHighSeconds("99999999", "3600", "604800").kind);
        assertEquals(FormValidation.Kind.WARNING, config.doCheckCfrHighPercent("20", "5", "15").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckCfrHighPercent("120", "5", "15").kind);
        assertSame(FormValidation.Kind.OK, config.doCheckCfrHighPercent("10", "5", "15").kind);
    }
}
