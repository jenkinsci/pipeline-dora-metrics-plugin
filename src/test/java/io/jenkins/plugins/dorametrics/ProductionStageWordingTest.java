package io.jenkins.plugins.dorametrics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What README, the setting's description and its help say about stage mode, so the rule and the default cannot move without them. */
class ProductionStageWordingTest {

    private static String resource(String name) throws IOException {
        try (InputStream in = DoraGlobalConfiguration.class.getResourceAsStream("DoraGlobalConfiguration/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("\\s+", " ");
        }
    }

    private static String readme() throws IOException {
        return Files.readString(Path.of("README.md"), StandardCharsets.UTF_8).replaceAll("\\s+", " ");
    }

    @Test
    void deployStagesWithOneNameCountAsAttemptsOfOneStage() throws IOException {
        String readme = readme();
        String form = resource("config.jelly");
        assertAll(
                () -> assertTrue(readme.contains("That needs the region in the stage name, since stages with the same name in "
                        + "one build count as attempts of one stage, so in a matrix or in parallel branches that reuse one "
                        + "stage name the deployment passed when any of them passed."), "README"),
                () -> assertTrue(form.contains("Stages with the same name in one build count as attempts of one stage, so a "
                        + "failed region fails the deployment only when the region is in the stage name."), "the form"));
    }

    @Test
    void aBuildOfAJobWithoutStagesHasItsOwnResult() throws IOException {
        String clause = "with the build's own result, so an aborted or not built build of it is not a deployment.";
        String readme = readme();
        String form = resource("config.jelly");
        String help = resource("help-deploymentsFromProductionStage.html");
        assertAll(
                () -> assertTrue(readme.contains("counts when its job name matches the pattern, " + clause), "README"),
                () -> assertTrue(form.contains("counts when its job name matches, " + clause), "the form"),
                () -> assertTrue(help.contains("when its job name matches, " + clause), "the help"));
    }

    @Test
    void theDocsDescribeTheDefaultAsItIs() throws IOException {
        String words = "a name that says deploy, promote, rollout or ship and also prod, production, prd or live";
        String readme = readme();
        String form = resource("config.jelly");
        assertAll(
                () -> assertTrue(readme.contains("The default matches " + words + ", in any order and any case, such as Deploy "
                        + "to production, prod-deploy, Promote to prd or Go live deploy."), "README"),
                () -> assertTrue(readme.contains("which ignores case and matches " + words), "README settings"),
                () -> assertTrue(readme.contains("a name that says release but not deploy, such as Release to production"),
                        "README misses"),
                () -> assertTrue(readme.contains("such as Smoke test prod after deploy or Prod deploy dry-run"),
                        "README false matches"),
                () -> assertTrue(form.contains("The default matches " + words + ", in any order and any case."), "the form"),
                () -> assertTrue(form.contains("registry or notify in them"), "the form"),
                () -> assertFalse(readme.contains("deploy, release, promote"), "README"),
                () -> assertFalse(form.contains("deploy, release, promote"), "the form"));
    }

    @Test
    void readmeSaysWhatPendingBuildsCountsAndThatNotApplicableMayMeanNotCheckedYet() throws IOException {
        String readme = readme();
        assertAll(
                () -> assertTrue(readme.contains("Deployment Frequency is N/A when no such build ran in the period, or while "
                        + "those that ran are not checked yet,"), "README"),
                () -> assertTrue(readme.contains("Besides the builds of the period, `pending_builds` counts a job's builds since its settling "
                        + "successful deployment before the period"), "README"),
                () -> assertTrue(readme.contains("That is the last successful deployment before the period that was still")
                        && readme.contains("the newest finished deployment when it ended"), "README settling"),
                () -> assertTrue(readme.contains("A lead time after a build that is not checked yet is left out, since that build "
                        + "may have deployed the commits."), "README"));
    }

    @Test
    void readmeSaysARecoveryAfterABuildNotCheckedYetIsLeftOut() throws IOException {
        assertTrue(readme().contains("A recovery after a build that is not checked yet is left out too, since that build may have "
                + "started or ended a failure."), "README");
    }
}
