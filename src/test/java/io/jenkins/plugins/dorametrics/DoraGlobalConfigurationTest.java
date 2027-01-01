package io.jenkins.plugins.dorametrics;

import hudson.ExtensionList;
import hudson.diagnosis.OldDataMonitor;
import hudson.util.FormValidation;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator.DoraBand;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;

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
        assertEquals(".*", config.getProductionJobPattern());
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
    void validateHistoryImportDaysRejectsInvalid() {
        FormValidation zero = config.doCheckHistoryImportDays("0");
        assertEquals(FormValidation.Kind.ERROR, zero.kind);
        assertEquals("Build history import days must be at least 1", zero.getMessage());
        assertEquals(FormValidation.Kind.ERROR, config.doCheckHistoryImportDays("-5").kind);

        FormValidation text = config.doCheckHistoryImportDays("abc");
        assertEquals(FormValidation.Kind.ERROR, text.kind);
        assertEquals("Build history import days must be a whole number", text.getMessage());
        assertEquals(FormValidation.Kind.ERROR, config.doCheckHistoryImportDays("1.5").kind);

        assertEquals(FormValidation.Kind.OK, config.doCheckHistoryImportDays("1").kind);
        assertEquals(FormValidation.Kind.OK, config.doCheckHistoryImportDays("365").kind);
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

    private static final String[] THRESHOLDS = {"dfEliteThreshold", "dfHighThreshold", "dfMediumThreshold",
            "ltEliteSeconds", "ltHighSeconds", "ltMediumSeconds", "mttrEliteSeconds", "mttrHighSeconds",
            "mttrMediumSeconds", "cfrElitePercent", "cfrHighPercent", "cfrMediumPercent"};

    /** The most seconds a time threshold can hold and still be counted in milliseconds. */
    private static final long MOST_SECONDS = Long.MAX_VALUE / 1000;

    private static Map<String, Object> thresholds(DoraGlobalConfiguration c) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("dfEliteThreshold", c.getDfEliteThreshold());
        v.put("dfHighThreshold", c.getDfHighThreshold());
        v.put("dfMediumThreshold", c.getDfMediumThreshold());
        v.put("ltEliteSeconds", c.getLtEliteSeconds());
        v.put("ltHighSeconds", c.getLtHighSeconds());
        v.put("ltMediumSeconds", c.getLtMediumSeconds());
        v.put("mttrEliteSeconds", c.getMttrEliteSeconds());
        v.put("mttrHighSeconds", c.getMttrHighSeconds());
        v.put("mttrMediumSeconds", c.getMttrMediumSeconds());
        v.put("cfrElitePercent", c.getCfrElitePercent());
        v.put("cfrHighPercent", c.getCfrHighPercent());
        v.put("cfrMediumPercent", c.getCfrMediumPercent());
        return v;
    }

    private static Map<String, Object> defaults() {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("dfEliteThreshold", 1.0);
        v.put("dfHighThreshold", 0.142);
        v.put("dfMediumThreshold", 0.033);
        v.put("ltEliteSeconds", 86400L);
        v.put("ltHighSeconds", 604800L);
        v.put("ltMediumSeconds", 2592000L);
        v.put("mttrEliteSeconds", 3600L);
        v.put("mttrHighSeconds", 86400L);
        v.put("mttrMediumSeconds", 604800L);
        v.put("cfrElitePercent", 5.0);
        v.put("cfrHighPercent", 10.0);
        v.put("cfrMediumPercent", 15.0);
        return v;
    }

    @Test
    void theFormStoresTheDefaultOrTheCapForAThresholdTheBandsCannotUse() throws Exception {
        Map<String, Object> capped = new LinkedHashMap<>();
        for (String field : THRESHOLDS) {
            // deploys a day have no cap
            capped.put(field, field.endsWith("Seconds") ? (Object) MOST_SECONDS
                    : field.endsWith("Percent") ? (Object) 100.0 : (Object) 1e30);
        }
        for (String input : new String[] {"NaN", "Infinity", "-Infinity", "1e30"}) {
            JSONObject json = new JSONObject();
            for (String field : THRESHOLDS) {
                json.put(field, input);
            }
            config.configure((StaplerRequest2) null, json);
            assertEquals(input.equals("1e30") ? capped : defaults(), thresholds(config), "posted " + input);
        }

        JSONObject json = new JSONObject();
        json.put("cfrMediumPercent", "NaN");
        config.configure((StaplerRequest2) null, json);
        File file = new File(j.jenkins.getRootDir(), DoraGlobalConfiguration.class.getName() + ".xml");
        String saved = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        assertTrue(saved.contains("<cfrMediumPercent>15.0</cfrMediumPercent>"), saved);
    }

    @Test
    void theFormSavesTheMaximumTimeAsItIsAndCapsOneMoreWithAWarning() throws Exception {
        for (String posted : new String[] {"9223372036854775", "9223372036854776"}) {
            JSONObject json = new JSONObject();
            for (String field : THRESHOLDS) {
                if (field.endsWith("Seconds")) json.put(field, posted);
            }
            try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(20)) {
                config.configure((StaplerRequest2) null, json);
                for (Map.Entry<String, Object> stored : thresholds(config).entrySet()) {
                    if (stored.getKey().endsWith("Seconds")) assertEquals(MOST_SECONDS, stored.getValue(), stored.getKey());
                }
                List<String> warnings = logs.getMessages();
                if (posted.equals("9223372036854775")) {
                    assertEquals(List.of(), warnings, "the maximum is kept as it is");
                } else {
                    assertEquals(6, warnings.size(), warnings.toString());
                    assertTrue(warnings.stream().allMatch(w -> w.contains(" 9223372036854776 is above the maximum")),
                            warnings.toString());
                }
            }
        }
    }

    @Test
    void aSavedFileWithThresholdsTheBandsCannotUseIsReadAsDefaultsOrCaps() throws Exception {
        config.save();
        File file = new File(j.jenkins.getRootDir(), DoraGlobalConfiguration.class.getName() + ".xml");
        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(file.toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                + "  <cfrMediumPercent>NaN</cfrMediumPercent>\n"
                + "  <dfHighThreshold>Infinity</dfHighThreshold>\n"
                + "  <cfrElitePercent>-Infinity</cfrElitePercent>\n"
                + "  <ltEliteSeconds>NaN</ltEliteSeconds>\n"
                + "  <ltHighSeconds>99999999999999999999</ltHighSeconds>\n"
                + "  <ltMediumSeconds>86400.0</ltMediumSeconds>\n"
                + "  <mttrEliteSeconds>-5</mttrEliteSeconds>\n"
                + "  <mttrMediumSeconds>" + Long.MAX_VALUE + "</mttrMediumSeconds>\n"
                + "  <retentionDays>90</retentionDays>\n</" + root + ">\n", StandardCharsets.UTF_8);

        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(20)) {
            config.load();
            Map<String, Object> expected = defaults();
            expected.put("mttrEliteSeconds", 0L);
            expected.put("mttrMediumSeconds", MOST_SECONDS);
            assertEquals(expected, thresholds(config));
            assertEquals(90, config.getRetentionDays(), "the rest of the file is read");

            // one warning for each value replaced; a time a long cannot hold, or not a whole number, is not read at all
            List<String> warnings = logs.getMessages();
            assertEquals(5, warnings.size(), warnings.toString());
            for (String field : new String[] {"cfrMediumPercent", "dfHighThreshold", "cfrElitePercent",
                    "mttrEliteSeconds", "mttrMediumSeconds"}) {
                assertTrue(warnings.stream().anyMatch(w -> w.contains(field)), field + " in " + warnings);
            }
        }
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
