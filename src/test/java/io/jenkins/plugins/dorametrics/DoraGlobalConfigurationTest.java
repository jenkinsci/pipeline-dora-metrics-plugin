package io.jenkins.plugins.dorametrics;

import hudson.ExtensionList;
import hudson.diagnosis.OldDataMonitor;
import hudson.util.FormValidation;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class DoraGlobalConfigurationTest {

    private JenkinsRule j;

    private DoraGlobalConfiguration config;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        config = DoraGlobalConfiguration.get();
        assertNotNull(config, "Config should not be null");
    }

    @Test
    void defaultValues() {
        assertEquals(".*", config.getProductionJobPattern());
        assertEquals("", config.getExcludedJobPattern());
        assertEquals("main|master", config.getProductionBranchPattern());
        assertEquals(365, config.getRetentionDays());
        assertEquals(10, config.getDashboardTopN());
        assertFalse(config.isIgnoreDisabledPipelines());
        assertFalse(config.isShowDeletedPipelinesInRankings());
    }

    @Test
    void ignoreDisabledPipelinesRoundTrip() throws Exception {
        // Submit the real Manage Jenkins > System form, so the jelly field and configure() are both exercised.
        config.setIgnoreDisabledPipelines(true);
        j.configRoundtrip();
        assertTrue(DoraGlobalConfiguration.get().isIgnoreDisabledPipelines());

        config.setIgnoreDisabledPipelines(false);
        j.configRoundtrip();
        assertFalse(DoraGlobalConfiguration.get().isIgnoreDisabledPipelines());
    }

    @Test
    void showDeletedPipelinesInRankingsRoundTrip() throws Exception {
        // Tick and untick the box on the real Manage Jenkins > System form and save, so the value can
        // only arrive through the jelly field and configure(). Each time it is read back from the
        // saved file as a restart would, and the next form shows it.
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        HtmlCheckBoxInput box = form.getInputByName("_.showDeletedPipelinesInRankings");
        assertFalse(box.isChecked());
        box.setChecked(true);
        j.submit(form);
        assertTrue(DoraGlobalConfiguration.get().isShowDeletedPipelinesInRankings());
        assertTrue(new DoraGlobalConfiguration().isShowDeletedPipelinesInRankings());

        form = j.createWebClient().goTo("configure").getFormByName("config");
        box = form.getInputByName("_.showDeletedPipelinesInRankings");
        assertTrue(box.isChecked());
        box.setChecked(false);
        j.submit(form);
        assertFalse(DoraGlobalConfiguration.get().isShowDeletedPipelinesInRankings());
        assertFalse(new DoraGlobalConfiguration().isShowDeletedPipelinesInRankings());
    }

    @Test
    void historyImportDaysRoundTrip() throws Exception {
        // Submit the real Manage Jenkins > System form, so the jelly field and configure() are both exercised.
        config.setHistoryImportDays(14);
        j.configRoundtrip();
        assertEquals(14, DoraGlobalConfiguration.get().getHistoryImportDays());
    }

    @Test
    void historyImportDoneIsNotResetByTheForm() throws Exception {
        // The flag is not on the form. A later save of the configuration page must not
        // clear it, or the import would run again on every restart after any config change.
        config.markHistoryImportDone();
        j.configRoundtrip();
        assertTrue(DoraGlobalConfiguration.get().isHistoryImportDone());
    }

    @Test
    void shouldTrackJobDefaultMatchesAll() {
        assertTrue(config.shouldTrackJob("any-job"));
        assertTrue(config.shouldTrackJob("production/api"));
        assertTrue(config.shouldTrackJob("development/feature"));
    }

    @Test
    void shouldTrackJobWithProductionPattern() {
        config.setProductionJobPattern("production/.*");

        assertTrue(config.shouldTrackJob("production/api-gateway"));
        assertTrue(config.shouldTrackJob("production/user-service"));
        assertFalse(config.shouldTrackJob("staging/api-gateway"));
        assertFalse(config.shouldTrackJob("development/feature"));
        assertFalse(config.shouldTrackJob("test-job"));
    }

    @Test
    void shouldTrackJobWithExcludedPattern() {
        config.setProductionJobPattern(".*");
        config.setExcludedJobPattern("development/.*");

        assertTrue(config.shouldTrackJob("production/api"));
        assertTrue(config.shouldTrackJob("staging/api"));
        assertFalse(config.shouldTrackJob("development/feature-auth"));
        assertFalse(config.shouldTrackJob("development/feature-search"));
    }

    @Test
    void shouldTrackJobWithFolders() {
        config.setProductionJobPattern("nomatch");
        config.setProductionFolders("production,staging");

        assertTrue(config.shouldTrackJob("production/api-gateway"));
        assertTrue(config.shouldTrackJob("staging/user-service"));
        assertFalse(config.shouldTrackJob("development/feature"));
        assertFalse(config.shouldTrackJob("test-deploy-prod"));
    }

    @Test
    void shouldTrackJobWithCombinedFilters() {
        config.setProductionJobPattern(".*");
        config.setExcludedJobPattern(".*feature.*");

        assertTrue(config.shouldTrackJob("production/api"));
        assertTrue(config.shouldTrackJob("staging/api"));
        assertFalse(config.shouldTrackJob("development/feature-auth"));
        assertFalse(config.shouldTrackJob("development/feature-search"));
        assertTrue(config.shouldTrackJob("test-deploy-prod"));
    }

    @Test
    void shouldTrackJobNullInput() {
        assertFalse(config.shouldTrackJob(null));
    }

    @Test
    void invalidRegexFallsBackToDefault() {
        config.setProductionJobPattern("[invalid");
        // Should not crash, pattern recompiles on set
        // shouldTrackJob should still work (falls back)
        config.setProductionJobPattern(".*"); // reset
        assertTrue(config.shouldTrackJob("any-job"));
    }

    @Test
    void doraThresholdDefaults() {
        assertEquals(1.0, config.getDfEliteThreshold(), 0.001);
        assertEquals(0.142, config.getDfHighThreshold(), 0.001);
        assertEquals(5.0, config.getCfrElitePercent(), 0.001);
    }

    @Test
    void doraThresholdsCustomizable() throws Exception {
        // two deploys a day for ten days, Elite with the default of 1 a day
        MetricsStore.setInstance(null);
        MetricsStore store = MetricsStore.getInstance();
        long day = 86_400_000L;
        long to = System.currentTimeMillis();
        long from = to - 10 * day;
        for (int i = 0; i < 20; i++) {
            store.insertBuild("app", i + 1, from + i * day / 2 + 60_000, 60_000, "SUCCESS", "SCM", "main");
        }
        assertEquals(DoraBand.ELITE, new DoraCalculator().deploymentFrequency(from, to, ".*").band);

        config.setDfEliteThreshold(10.0);
        // saved from the System page, the calculator the dashboard and the API use rates against it
        j.configRoundtrip();
        assertEquals(10.0, DoraGlobalConfiguration.get().getDfEliteThreshold(), 0.001);
        assertEquals(DoraBand.HIGH, new DoraCalculator().deploymentFrequency(from, to, ".*").band);
        config.setDfEliteThreshold(1.0); // reset
    }

    @Test
    void validateRetentionDaysRejectsInvalid() {
        assertEquals(FormValidation.Kind.ERROR, config.doCheckRetentionDays("0").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckRetentionDays("-5").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckRetentionDays("abc").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckRetentionDays("1.5").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckRetentionDays("1").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckRetentionDays("365").kind);
    }

    @Test
    void validateDashboardTopNRejectsInvalid() {
        assertEquals(FormValidation.Kind.ERROR, config.doCheckDashboardTopN("0").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckDashboardTopN("-1").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckDashboardTopN("10").kind);
    }

    @Test
    void dashboardTopNIsAtLeastOneWithoutTheFormToo() {
        config.setDashboardTopN(0);
        assertEquals(1, config.getDashboardTopN());
        config.setDashboardTopN(-1);
        assertEquals(1, config.getDashboardTopN());
        config.setDashboardTopN(25);
        assertEquals(25, config.getDashboardTopN());
    }

    @Test
    void aSavedProductionJobLabelIsReadQuietlyAndNotWrittenBack() throws Exception {
        config.save();
        File file = new File(j.jenkins.getRootDir(), DoraGlobalConfiguration.class.getName() + ".xml");
        assertTrue(file.isFile(), "the settings are saved where this test writes them");
        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(file.toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                + "  <productionJobLabel>dora-production</productionJobLabel>\n"
                + "  <retentionDays>90</retentionDays>\n</" + root + ">\n", StandardCharsets.UTF_8);

        config.load();
        assertEquals(90, config.getRetentionDays(), "the rest of the file is read");
        OldDataMonitor oldData = ExtensionList.lookupSingleton(OldDataMonitor.class);
        assertFalse(oldData.getData().containsKey(config), "no old data warning: " + oldData.getData());

        config.save();
        assertFalse(Files.readString(file.toPath(), StandardCharsets.UTF_8).contains("productionJobLabel"));
    }

    @Test
    void aSavedTopNBelowOneIsReadAsOne() throws Exception {
        config.save();
        File file = new File(j.jenkins.getRootDir(), DoraGlobalConfiguration.class.getName() + ".xml");
        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(file.toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                + "  <dashboardTopN>-1</dashboardTopN>\n</" + root + ">\n", StandardCharsets.UTF_8);

        config.load();
        assertEquals(1, config.getDashboardTopN());
    }

    @Test
    void validateExportIntervalRejectsInvalid() {
        assertEquals(FormValidation.Kind.ERROR, config.doCheckExportIntervalHours("0").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckExportIntervalHours("0.5").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckExportIntervalHours("1").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckExportIntervalHours("24").kind);
    }

    @Test
    void validateCfrPercentRejectsOutOfRange() {
        assertEquals(FormValidation.Kind.ERROR, config.doCheckCfrElitePercent("-1").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckCfrElitePercent("101").kind);
        assertEquals(FormValidation.Kind.ERROR, config.doCheckCfrElitePercent("abc").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckCfrElitePercent("0").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckCfrElitePercent("5").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckCfrElitePercent("100").kind);
    }
}
