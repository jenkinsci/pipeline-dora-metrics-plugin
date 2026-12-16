package io.jenkins.plugins.dorametrics;

import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.dorametrics.store.MetricsStore;
import io.jenkins.plugins.dorametrics.store.ProbeBuilds;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlCheckBoxInput;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.kohsuke.stapler.StaplerRequest2;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.Level;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Count Deployments From a Production Stage and Production Stage Pattern, through the form, Configuration as
 * Code and the saved file, and the check that tells an administrator which recorded stages a
 * pattern matches.
 */
@WithJenkins
class ProductionStageSettingsTest {

    private static final String DEFAULT_PATTERN = DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN;
    /** The pattern the stage checks below are written for. */
    private static final String DEPLOY_PROD = "(?i).*deploy.*prod.*";
    private static final String NOT_A_REGEX = "Deploy to [prod";

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
        MetricsStore.setInstance(null);
    }

    private File settingsFile() {
        return new File(j.jenkins.getRootDir(), DoraGlobalConfiguration.class.getName() + ".xml");
    }

    private String saved() throws Exception {
        return Files.readString(settingsFile().toPath(), StandardCharsets.UTF_8);
    }

    /** The pattern check as the form calls it with Count Deployments From a Production Stage checked. */
    private String check(JenkinsRule.WebClient wc, String value) throws Exception {
        return check(wc, value, true);
    }

    /** The pattern check as the form calls it, a POST with a crumb and the box's state, for {@code wc}'s user. */
    private String check(JenkinsRule.WebClient wc, String value, boolean fromStage) throws Exception {
        WebResponse res = checkResponse(wc, value, fromStage, HttpMethod.POST);
        assertEquals(200, res.getStatusCode(), "the form has a check for Production Stage Pattern");
        return res.getContentAsString();
    }

    private WebResponse checkResponse(JenkinsRule.WebClient wc, String value, boolean fromStage, HttpMethod method)
            throws Exception {
        wc.setThrowExceptionOnFailingStatusCode(false);
        WebRequest req = new WebRequest(new URL(j.getURL() + "descriptorByName/" + DoraGlobalConfiguration.class.getName()
                + "/checkProductionStagePattern?value=" + URLEncoder.encode(value, StandardCharsets.UTF_8)
                + "&deploymentsFromProductionStage=" + fromStage), method);
        if (method == HttpMethod.POST) {
            wc.addCrumb(req);
        }
        return wc.getPage(req).getWebResponse();
    }

    private void readers() {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("reader"));
    }

    @Test
    void bothSettingsRoundTripThroughTheForm() throws Exception {
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        List<HtmlInput> box = form.getInputsByName("_.deploymentsFromProductionStage");
        List<HtmlInput> pattern = form.getInputsByName("_.productionStagePattern");
        assertEquals(1, box.size(), "the form has Count Deployments From a Production Stage");
        assertEquals(1, pattern.size(), "the form has Production Stage Pattern");
        assertFalse(((HtmlCheckBoxInput) box.get(0)).isChecked(), "every build counts by default");
        assertEquals(DEFAULT_PATTERN, pattern.get(0).getValue());

        ((HtmlCheckBoxInput) box.get(0)).setChecked(true);
        pattern.get(0).setValue("Ship to prod.*");
        j.submit(form);
        for (int pass = 1; pass <= 2; pass++) {
            String xml = saved();
            assertTrue(xml.contains("<deploymentsFromProductionStage>true</deploymentsFromProductionStage>"), pass + ": " + xml);
            assertTrue(xml.contains("<productionStagePattern>Ship to prod.*</productionStagePattern>"), pass + ": " + xml);
            // the form shows what was saved, and saving it unchanged keeps both
            j.configRoundtrip();
        }

        form = j.createWebClient().goTo("configure").getFormByName("config");
        assertTrue(((HtmlCheckBoxInput) form.getInputByName("_.deploymentsFromProductionStage")).isChecked());
        assertEquals("Ship to prod.*", form.getInputByName("_.productionStagePattern").getValue());
        ((HtmlCheckBoxInput) form.getInputByName("_.deploymentsFromProductionStage")).setChecked(false);
        j.submit(form);
        assertTrue(saved().contains("<deploymentsFromProductionStage>false</deploymentsFromProductionStage>"), saved());
        assertTrue(saved().contains("<productionStagePattern>Ship to prod.*</productionStagePattern>"),
                "unchecking the box keeps the pattern: " + saved());
        j.configRoundtrip();
        form = j.createWebClient().goTo("configure").getFormByName("config");
        assertFalse(((HtmlCheckBoxInput) form.getInputByName("_.deploymentsFromProductionStage")).isChecked());
        assertEquals("Ship to prod.*", form.getInputByName("_.productionStagePattern").getValue());
    }

    @Test
    void aMissingValueOrOneThatIsNotABooleanCountsEveryBuild(@TempDir Path dir) throws Exception {
        assertEquals("every_build", io.jenkins.plugins.dorametrics.dora.DoraCalculator.deploymentsFrom(DoraGlobalConfiguration.get()),
                "the default");
        DoraGlobalConfiguration.get().setDeploymentsFromProductionStage(true);
        DoraGlobalConfiguration.get().setProductionStagePattern("Ship to prod.*");
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, new JSONObject());
        assertEquals("every_build", io.jenkins.plugins.dorametrics.dora.DoraCalculator.deploymentsFrom(DoraGlobalConfiguration.get()),
                "settings posted without the box");
        assertEquals("Ship to prod.*", DoraGlobalConfiguration.get().getProductionStagePattern(),
                "settings posted without the pattern keep it");
        for (String value : new String[] {"\"maybe\"", "2", "\"\""}) {
            Path yaml = dir.resolve("value.yml");
            Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: " + value
                    + "\n", StandardCharsets.UTF_8);
            ConfigurationAsCode.get().configure(yaml.toString());
            assertEquals("every_build", io.jenkins.plugins.dorametrics.dora.DoraCalculator.deploymentsFrom(DoraGlobalConfiguration.get()),
                    "Configuration as Code with " + value);
        }
        String root = DoraGlobalConfiguration.class.getName();
        for (String element : new String[] {"<deploymentsFromProductionStage>yes</deploymentsFromProductionStage>",
                "<deploymentsFromProductionStage>maybe</deploymentsFromProductionStage>", "<deploymentsFromProductionStage/>", ""}) {
            Files.writeString(settingsFile().toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n  " + element
                    + "\n  <retentionDays>90</retentionDays>\n</" + root + ">\n", StandardCharsets.UTF_8);
            DoraGlobalConfiguration loaded = new DoraGlobalConfiguration();
            assertEquals("every_build", io.jenkins.plugins.dorametrics.dora.DoraCalculator.deploymentsFrom(loaded),
                    "the settings file with " + (element.isEmpty() ? "no value" : element));
            assertEquals(90, loaded.getRetentionDays());
        }
    }

    @Test
    void theBoxHasTheNameItShows() throws Exception {
        org.htmlunit.html.HtmlPage page = j.createWebClient().goTo("manage/configure");
        HtmlInput box = page.getElementByName("_.deploymentsFromProductionStage");
        String labelledBy = box.getAttribute("aria-labelledby");
        assertFalse(labelledBy.isEmpty(), "the box names its label: " + box.asXml());
        assertEquals("Count Deployments From a Production Stage", page.getElementById(labelledBy).getTextContent().trim());
    }

    @Test
    void bothSettingsApplyThroughConfigurationAsCodeAndAreExported(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("stage.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: true\n"
                + "    productionStagePattern: \"Ship to prod.*\"\n", StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> ConfigurationAsCode.get().configure(yaml.toString()));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);
        assertTrue(exported.contains("deploymentsFromProductionStage: true"), exported);
        assertTrue(exported.contains("productionStagePattern: \"Ship to prod.*\""), exported);
        assertTrue(saved().contains("<productionStagePattern>Ship to prod.*</productionStagePattern>"), saved());
    }

    @Test
    void everyWayTheSettingsChangeHandsThePatternToTheStageNameCheck(@TempDir Path dir) throws Exception {
        MetricsStore store = MetricsStore.getInstance();
        ProbeBuilds.record(store, System.currentTimeMillis() - 3_600_000L);
        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        assertEquals(null, ProbeBuilds.stagePatternHandedTo(store), "unchecked by default");

        // as a script sets them
        config.setDeploymentsFromProductionStage(true);
        assertEquals(DEFAULT_PATTERN, ProbeBuilds.stagePatternHandedTo(store));
        config.setProductionStagePattern("Smoke.*");
        assertEquals("Smoke.*", ProbeBuilds.stagePatternHandedTo(store));
        ProbeBuilds.classifyNow(store);
        long now = System.currentTimeMillis();
        long[] counts = store.countStageDeployments(now - 86_400_000L, now, ".*",
                io.jenkins.plugins.dorametrics.store.JobScope.excluding(java.util.Set.of()), null, "Smoke.*");
        assertEquals("[0, 2, 2, 0]", java.util.Arrays.toString(counts), "the two smoke tests that failed, and nothing pending");
        config.setDeploymentsFromProductionStage(false);
        assertEquals(null, ProbeBuilds.stagePatternHandedTo(store));

        // Configuration as Code
        Path yaml = dir.resolve("stage.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: true\n"
                + "    productionStagePattern: \"Ship to prod.*\"\n", StandardCharsets.UTF_8);
        ConfigurationAsCode.get().configure(yaml.toString());
        assertEquals("Ship to prod.*", ProbeBuilds.stagePatternHandedTo(store));

        // the form
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        form.getInputByName("_.productionStagePattern").setValue(DEPLOY_PROD);
        j.submit(form);
        assertEquals(DEPLOY_PROD, ProbeBuilds.stagePatternHandedTo(store));
        HtmlForm again = j.createWebClient().goTo("configure").getFormByName("config");
        ((HtmlCheckBoxInput) again.getInputByName("_.deploymentsFromProductionStage")).setChecked(false);
        j.submit(again);
        assertEquals(null, ProbeBuilds.stagePatternHandedTo(store));
    }

    @Test
    void theFormKeepsTheDefaultForAPatternThatIsNotARegexAndTheCheckSaysSo() throws Exception {
        String said = check(j.createWebClient(), NOT_A_REGEX);
        assertTrue(said.contains("error") && said.contains("Not a valid regular expression, " + DEFAULT_PATTERN
                + " would be used instead"), said);
        assertFalse(check(j.createWebClient(), "Ship to prod.*").contains("error"));

        JSONObject posted = new JSONObject();
        posted.put("deploymentsFromProductionStage", true);
        posted.put("productionStagePattern", NOT_A_REGEX);
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, posted);
        assertTrue(saved().contains("<productionStagePattern>" + DEFAULT_PATTERN + "</productionStagePattern>"), saved());
    }

    @Test
    void aPatternThatIsNotARegexFromConfigurationAsCodeOrTheFileGetsTheDefaultWithAWarning(@TempDir Path dir) throws Exception {
        Path yaml = dir.resolve("bad.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: true\n"
                + "    productionStagePattern: \"" + NOT_A_REGEX + "\"\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            assertDoesNotThrow(() -> ConfigurationAsCode.get().configure(yaml.toString()));
            assertTrue(logs.getMessages().stream().anyMatch(w -> w.contains("Production Stage Pattern " + NOT_A_REGEX
                    + " is not a valid regular expression, " + DEFAULT_PATTERN + " is used instead")), logs.getMessages().toString());
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);
        assertFalse(exported.contains(NOT_A_REGEX), exported);

        DoraGlobalConfiguration config = DoraGlobalConfiguration.get();
        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(settingsFile().toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                + "  <deploymentsFromProductionStage>true</deploymentsFromProductionStage>\n"
                + "  <productionStagePattern>" + NOT_A_REGEX + "</productionStagePattern>\n"
                + "  <retentionDays>90</retentionDays>\n</" + root + ">\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            config.load();
            assertEquals(1, logs.getMessages().size(), logs.getMessages().toString());
            assertTrue(logs.getMessages().get(0).contains(NOT_A_REGEX + " is not a valid regular expression"), logs.getMessages().toString());
        }
        assertEquals(90, config.getRetentionDays(), "the rest of the file is read");
        config.save();
        assertTrue(saved().contains("<productionStagePattern>" + DEFAULT_PATTERN + "</productionStagePattern>"), saved());
        assertTrue(saved().contains("<deploymentsFromProductionStage>true</deploymentsFromProductionStage>"), saved());
    }

    /** A repetition that reads no character on each round, so only its count bounds it. */
    private static final String REPEATS = "Deploy(?:$){300000000}x";

    @Test
    void aPatternThatRepeatsMoreThan256TimesOrRepeatsAPartThatReadsNothingIsRefusedAndTheDefaultUsedInstead(@TempDir Path dir)
            throws Exception {
        for (String refused : new String[] {REPEATS, "(?:(?:^){30000}){30000}x", "Deploy to prod.{257}", "Deploy{1,1000}",
                "(?:(?:(?:^){256}){256}){256}x", "(?:(?:^){256}){256}Deploy", ".*.*(?:(?:){2}){2}x", "(?:\\b|-){2}Deploy"}) {
            String said = check(j.createWebClient(), refused, false);
            assertTrue(said.contains("error") && said.contains(DEFAULT_PATTERN + " would be used instead"), refused + ": " + said);
        }
        assertTrue(check(j.createWebClient(), "(?:^){2}Deploy", false).contains(
                "Repeats two times or more a part that can match without reading a character, "), "the reason in plain words");
        for (String kept : new String[] {"Deploy to prod.{256}", "[{]999}Deploy", "\\{999}Deploy.*", "\\Q{999}\\E.*",
                "(?:^)+Deploy", "(?:^){0,256}Deploy", "(?:-?deploy.*){1,4}prod.*", "\\p{Alpha}{3}.*", "\\b{g}Deploy.*"}) {
            assertFalse(check(j.createWebClient(), kept, false).contains("error"), kept);
        }

        JSONObject posted = new JSONObject();
        posted.put("deploymentsFromProductionStage", true);
        posted.put("productionStagePattern", REPEATS);
        DoraGlobalConfiguration.get().configure((StaplerRequest2) null, posted);
        assertTrue(saved().contains("<productionStagePattern>" + DEFAULT_PATTERN + "</productionStagePattern>"), saved());

        Path yaml = dir.resolve("repeats.yml");
        Files.writeString(yaml, "unclassified:\n  doraGlobalConfiguration:\n    deploymentsFromProductionStage: true\n"
                + "    productionStagePattern: \"" + REPEATS + "\"\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            ConfigurationAsCode.get().configure(yaml.toString());
            assertTrue(logs.getMessages().stream().anyMatch(w -> w.contains("Production Stage Pattern " + REPEATS
                    + " repeats more than 256 times") && w.contains(DEFAULT_PATTERN + " is used instead")), logs.getMessages().toString());
        }
        assertEquals(DEFAULT_PATTERN, DoraGlobalConfiguration.get().getProductionStagePattern());

        String root = DoraGlobalConfiguration.class.getName();
        Files.writeString(settingsFile().toPath(), "<?xml version='1.1' encoding='UTF-8'?>\n<" + root + ">\n"
                + "  <deploymentsFromProductionStage>true</deploymentsFromProductionStage>\n"
                + "  <productionStagePattern>" + REPEATS + "</productionStagePattern>\n</" + root + ">\n", StandardCharsets.UTF_8);
        try (LogRecorder logs = new LogRecorder().record(DoraGlobalConfiguration.class, Level.WARNING).capture(10)) {
            DoraGlobalConfiguration.get().load();
            assertEquals(1, logs.getMessages().size(), logs.getMessages().toString());
            assertTrue(logs.getMessages().get(0).contains(REPEATS + " repeats more than 256 times"), logs.getMessages().toString());
        }
        assertEquals(DEFAULT_PATTERN, DoraGlobalConfiguration.get().getProductionStagePattern());
    }

    @Test
    void theCheckShowsTheMatchingStagesToAdministratorsOnly() throws Exception {
        ProbeBuilds.record(MetricsStore.getInstance(), System.currentTimeMillis() - 3_600_000L);
        readers();

        String matches = "Matches the recorded stages Deploy to production, Deploy to production-eu and Deploy to production-us.";
        assertTrue(check(j.createWebClient().login("admin"), DEPLOY_PROD).contains(matches),
                check(j.createWebClient().login("admin"), DEPLOY_PROD));
        assertTrue(check(j.createWebClient().login("admin"), "Smoke.*").contains("Matches the recorded stage Smoke test."));

        String toReader = check(j.createWebClient().login("reader"), DEPLOY_PROD);
        assertFalse(toReader.contains("Deploy to") || toReader.contains("Matches"), "stage names are build data: " + toReader);
        assertTrue(check(j.createWebClient().login("reader"), NOT_A_REGEX).contains("Not a valid regular expression"),
                "the syntax check is for anyone");

        WebResponse get = checkResponse(j.createWebClient().login("admin"), DEPLOY_PROD, true, HttpMethod.GET);
        assertNotEquals(200, get.getStatusCode(), "POST only");
        assertFalse(get.getContentAsString().contains("Deploy to production-eu"), get.getContentAsString());
    }

    @Test
    void whileEveryBuildCountsTheCheckLooksAtTheSyntaxOnly() throws Exception {
        ProbeBuilds.record(MetricsStore.getInstance(), System.currentTimeMillis() - 3_600_000L);

        String notInUse = check(j.createWebClient(), "Release to production", false);
        assertFalse(notInUse.contains("warning") || notInUse.contains("Matches"), "the pattern is not in use: " + notInUse);
        String names = check(j.createWebClient(), DEPLOY_PROD, false);
        assertFalse(names.contains("warning") || names.contains("Matches"), "no stage is read for a pattern not in use: " + names);
        assertTrue(check(j.createWebClient(), NOT_A_REGEX, false).contains("Not a valid regular expression"),
                "a pattern that is not a regex is still an error");

        HtmlInput field = j.createWebClient().goTo("manage/configure").getElementByName("_.productionStagePattern");
        assertEquals("deploymentsFromProductionStage", field.getAttribute("checkdependson"), "the form sends the box with the pattern");
    }

    @Test
    void theCheckSaysWhenNoRecordedStageMatchesYet() throws Exception {
        ProbeBuilds.record(MetricsStore.getInstance(), System.currentTimeMillis() - 3_600_000L);

        String said = check(j.createWebClient(), "Release to production");
        assertTrue(said.contains("warning") && said.contains("Matches no recorded stage yet."), said);
    }

    @Test
    void theCheckListsTheFirstFiveInOrderAndHowManyMore() throws Exception {
        MetricsStore store = MetricsStore.getInstance();
        long now = System.currentTimeMillis();
        for (int i = 7; i >= 1; i--) {
            ProbeBuilds.build(store, "app", i, now - i * 60_000L, "SUCCESS", "Deploy to prod-" + i + "=SUCCESS", "Build=SUCCESS");
        }

        String said = check(j.createWebClient(), DEPLOY_PROD);
        assertTrue(said.contains("Matches the recorded stages Deploy to prod-1, Deploy to prod-2, Deploy to prod-3, "
                + "Deploy to prod-4, Deploy to prod-5 and 2 more."), said);
    }

    @Test
    void theCheckEscapesStageNames() throws Exception {
        ProbeBuilds.build(MetricsStore.getInstance(), "app", 1, System.currentTimeMillis() - 60_000L, "SUCCESS",
                "<img src=x onerror=alert(1)> deploy prod=SUCCESS");

        String said = check(j.createWebClient(), DEPLOY_PROD);
        assertTrue(said.contains("&lt;img src=x onerror=alert(1)&gt; deploy prod"), said);
        assertFalse(said.contains("<img src=x"), said);
    }

    @Test
    void theCheckSaysWhenTheRecordedStagesCannotBeRead() throws Exception {
        MetricsStore store = MetricsStore.getInstance();
        ProbeBuilds.record(store, System.currentTimeMillis() - 3_600_000L);
        Path db = store.getDatabaseFile().toPath();
        Files.move(db, db.resolveSibling("metrics.db.moved"));
        try {
            String said = check(j.createWebClient(), DEPLOY_PROD);
            assertTrue(said.contains("warning") && said.contains("The recorded stages cannot be read right now."), said);
            assertFalse(said.contains("metrics.db") || said.toLowerCase().contains("sqlite"), said);
        } finally {
            Files.move(db.resolveSibling("metrics.db.moved"), db);
        }
    }
}
