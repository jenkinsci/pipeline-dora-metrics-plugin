package io.jenkins.plugins.pipeline_dora_metrics;

import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.export.HttpExportConfig;
import io.jenkins.plugins.dorametrics.export.S3ExportConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The example Configuration as Code file applies, setting by setting. A band threshold the
 * bands cannot use applies as its default or its cap, and an export never writes NaN.
 */
@WithJenkins
class ConfigurationAsCodeTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void theExampleConfigurationApplies() {
        try (LogRecorder logs = new LogRecorder()
                .record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            ConfigurationAsCode.get().configure(
                    getClass().getResource("configuration-as-code.yml").toExternalForm());
            assertTrue(logs.getMessages().isEmpty(), logs.getMessages().toString());
        }

        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals(".*-prod", config.getProductionJobPattern());
        assertEquals(".*-scratch", config.getExcludedJobPattern());
        assertEquals("deploy", config.getProductionFolders());
        assertEquals("main|release/.*", config.getProductionBranchPattern());
        assertFalse(config.isTrackAllBranches());
        assertTrue(config.isIgnoreDisabledPipelines());
        assertEquals(180, config.getRetentionDays());
        assertEquals(15, config.getDashboardTopN());
        assertTrue(config.isShowDeletedPipelinesInRankings());
        assertEquals(2.0, config.getDfEliteThreshold(), 0);
        assertEquals(43200, config.getLtEliteSeconds());
        assertEquals(43200, config.getMttrHighSeconds());
        assertEquals(20.0, config.getCfrMediumPercent(), 0);

        assertEquals(90, config.getHistoryImportDays());
        assertTrue(config.isExportEnabled());
        assertEquals(6, config.getExportIntervalHours());

        assertInstanceOf(HttpExportConfig.class, config.getExportStorage());
        HttpExportConfig httpConfig = (HttpExportConfig) config.getExportStorage();
        assertEquals("https://metrics.example.com/dora", httpConfig.getUrl());
        assertEquals("dora-export", httpConfig.getCredentialsId());

        assertTrue(config.shouldTrackJob("deploy/api"), "the job settings take effect");
        assertTrue(config.shouldTrackJob("api-prod"));
        assertFalse(config.shouldTrackJob("api-scratch"));
        assertFalse(config.shouldTrackJob("api-staging"));
    }

    @Test
    void aFileThatStillSetsTheProductionJobLabelApplies() {
        ConfigurationAsCode.get().configure(getClass().getResource("production-job-label.yml").toExternalForm());

        assertEquals(90, DoraGlobalConfiguration.get().getRetentionDays());
    }

    @Test
    void eachKindOfThresholdValueAppliesAsTheReadmeSays(@TempDir Path dir) throws Exception {
        Map<String, Function<DoraGlobalConfiguration, Object>> read = Map.of(
                "dfEliteThreshold", DoraGlobalConfiguration::getDfEliteThreshold,
                "dfHighThreshold", DoraGlobalConfiguration::getDfHighThreshold,
                "dfMediumThreshold", DoraGlobalConfiguration::getDfMediumThreshold,
                "ltEliteSeconds", DoraGlobalConfiguration::getLtEliteSeconds,
                "mttrMediumSeconds", DoraGlobalConfiguration::getMttrMediumSeconds,
                "cfrHighPercent", DoraGlobalConfiguration::getCfrHighPercent,
                "cfrMediumPercent", DoraGlobalConfiguration::getCfrMediumPercent);
        long mostSeconds = Long.MAX_VALUE / 1000;
        // field, a value set first that differs from the outcome, the value under test, what is stored or null when it
        // stays as it was, whether it warns
        Object[][] cases = {
                {"cfrMediumPercent", "\"30\"", "\"NaN\"", 15.0, true},
                {"cfrMediumPercent", "\"30\"", "NaN", 15.0, true},
                {"cfrHighPercent", "\"12\"", "\"Infinity\"", 10.0, true},
                {"dfHighThreshold", "\"0.5\"", "\"NaN\"", 0.142, true},
                {"dfEliteThreshold", "\"3\"", "\"Infinity\"", 1.0, true},
                {"dfMediumThreshold", "\"0.05\"", "\"-Infinity\"", 0.033, true},
                {"cfrMediumPercent", "\"30\"", "\"-5\"", 0.0, true},
                {"cfrMediumPercent", "\"30\"", "\"1e30\"", 100.0, true},
                {"ltEliteSeconds", "43200", "9223372036854775807", mostSeconds, true},
                {"mttrMediumSeconds", "43200", "\"9223372036854775807\"", mostSeconds, true},
                {"ltEliteSeconds", "43200", "\"-5\"", 0L, true},
                {"ltEliteSeconds", "43200", "9223372036854775", mostSeconds, false},
                // Configuration as Code makes 0 of a time it cannot read as a whole number of a long, before the setter
                {"ltEliteSeconds", "43200", "\"NaN\"", 0L, false},
                {"ltEliteSeconds", "43200", "\"86400.0\"", 0L, false},
                {"ltEliteSeconds", "43200", "99999999999999999999", 0L, false},
                // and skips an unquoted decimal without an error
                {"dfEliteThreshold", "\"3\"", "2.0", null, false},
                {"cfrMediumPercent", "\"30\"", ".nan", null, false},
                {"ltEliteSeconds", "43200", "86400.0", null, false},
        };
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        List<String> wrong = new ArrayList<>();
        int n = 0;
        for (Object[] c : cases) {
            String field = (String) c[0];
            Path yaml = dir.resolve("case" + ++n + ".yml");
            Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    " + field + ": " + c[1] + "\n",
                    StandardCharsets.UTF_8);
            ConfigurationAsCode.get().configure(yaml.toString());
            Object first = read.get(field).apply(config);
            Object expected = c[3] == null ? first : c[3];
            if (c[3] != null && first.equals(c[3])) wrong.add(field + ": " + c[1] + " set first gave the outcome " + first);
            Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    " + field + ": " + c[2] + "\n",
                    StandardCharsets.UTF_8);
            try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
                ConfigurationAsCode.get().configure(yaml.toString());
                Object stored = read.get(field).apply(config);
                boolean warned = logs.getMessages().stream().anyMatch(w -> w.contains(field));
                if (!expected.equals(stored) || warned != (Boolean) c[4]) {
                    wrong.add(field + ": " + c[2] + " after " + first + " stored " + stored + (warned ? " with" : " without")
                            + " a warning, expected " + expected + ((Boolean) c[4] ? " with" : " without") + " one");
                }
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    void jobAndBranchPatternsThatAreNotARegexGetTheirDefaultsWithAWarning(@TempDir Path dir) throws Exception {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        config.setProductionJobPattern("first");
        config.setExcludedJobPattern("first");
        config.setProductionBranchPattern("first");
        Path yaml = dir.resolve("bad-patterns.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    productionJobPattern: \"[prod\"\n"
                + "    excludedJobPattern: \"*-test\"\n    productionBranchPattern: \"main|[release\"\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            ConfigurationAsCode.get().configure(yaml.toString());
            assertPatternDefaultsWithOneWarningEach(config, logs);
        }
    }

    @Test
    void jobAndBranchPatternsThatAreNotARegexInTheSettingsFileGetTheirDefaultsWithAWarning() throws Exception {
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(j.jenkins.getRootDir().toPath().resolve(root + ".xml"),
                "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                        + "  <productionJobPattern>[prod</productionJobPattern>\n"
                        + "  <excludedJobPattern>*-test</excludedJobPattern>\n"
                        + "  <productionBranchPattern>main|[release</productionBranchPattern>\n"
                        + "  <retentionDays>90</retentionDays>\n</" + root + ">\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            config.load();
            assertPatternDefaultsWithOneWarningEach(config, logs);
        }
        assertEquals(90, config.getRetentionDays(), "the rest of the file is read");
    }

    private static void assertPatternDefaultsWithOneWarningEach(DoraGlobalConfiguration config, LogRecorder logs) {
        assertEquals(".*", config.getProductionJobPattern());
        assertEquals("", config.getExcludedJobPattern());
        assertEquals("main|master", config.getProductionBranchPattern());
        List<String> messages = logs.getMessages();
        for (String start : List.of(
                "Production Job Pattern [prod is not a valid regular expression, .* is used instead: ",
                "Excluded Job Pattern *-test is not a valid regular expression, nothing is used instead: ",
                "Production Branch Pattern main|[release is not a valid regular expression, main|master is used instead: ")) {
            assertEquals(1, messages.stream().filter(m -> m.startsWith(start)).count(), start + " in " + messages);
        }
    }

    @Test
    void anEmptyBranchPatternStaysEmpty(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("empty-branch.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    productionBranchPattern: \"\"\n",
                StandardCharsets.UTF_8);
        ConfigurationAsCode.get().configure(yaml.toString());

        assertEquals("", DoraGlobalConfiguration.get().getProductionBranchPattern(), "empty counts every branch");
    }

    @Test
    void anExportAfterANaNThresholdDoesNotWriteNaN(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("nan.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    cfrMediumPercent: \"NaN\"\n",
                StandardCharsets.UTF_8);
        ConfigurationAsCode.get().configure(yaml.toString());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);
        for (String line : exported.split("\n")) {
            assertFalse(line.contains("cfrMediumPercent") && line.contains("NaN"), line);
        }
    }

    @Test
    void anExportLeavesTheProductionJobLabelOut() throws Exception {
        ConfigurationAsCode.get().configure(getClass().getResource("production-job-label.yml").toExternalForm());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String yaml = out.toString(StandardCharsets.UTF_8);
        assertTrue(yaml.contains("retentionDays: 90"), yaml);
        assertFalse(yaml.contains("productionJobLabel"), yaml);
    }

    @Test
    void anS3ExportConfigurationAppliesAndCanBeExported(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("s3-export.yml");

        Files.writeString(yaml,
                "unclassified:\n"
                        + "  doraGlobalConfiguration:\n"
                        + "    historyImportDays: 90\n"
                        + "    exportEnabled: true\n"
                        + "    exportIntervalHours: 6\n"
                        + "    exportStorage:\n"
                        + "      s3ExportConfig:\n"
                        + "        endpoint: \"https://s3.example.com\"\n"
                        + "        bucket: \"dora\"\n"
                        + "        credentialsId: \"dora-export\"\n",
                StandardCharsets.UTF_8);

        try (LogRecorder logs = new LogRecorder()
                .record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            ConfigurationAsCode.get().configure(yaml.toString());
            assertTrue(logs.getMessages().isEmpty(), logs.getMessages().toString());
        }

        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals(90, config.getHistoryImportDays());
        assertTrue(config.isExportEnabled());
        assertEquals(6, config.getExportIntervalHours());

        assertInstanceOf(S3ExportConfig.class, config.getExportStorage());
        S3ExportConfig s3Config = (S3ExportConfig) config.getExportStorage();
        assertEquals("https://s3.example.com", s3Config.getEndpoint());
        assertEquals("dora", s3Config.getBucket());
        assertEquals("dora-export", s3Config.getCredentialsId());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);

        assertTrue(exported.contains("s3ExportConfig:"), exported);
        assertTrue(exported.contains("https://s3.example.com"), exported);
        assertTrue(exported.contains("bucket: \"dora\""), exported);
        assertTrue(exported.contains("credentialsId: \"dora-export\""), exported);
    }
}