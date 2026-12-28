package io.jenkins.plugins.dorametrics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What README and the setting's description say about the branch pattern, so the two cannot drift apart. */
class BranchPatternWordingTest {

    private static String form() throws IOException {
        try (InputStream in = DoraGlobalConfiguration.class.getResourceAsStream("DoraGlobalConfiguration/config.jelly")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("\\s+", " ");
        }
    }

    private static String readme() throws IOException {
        return Files.readString(Path.of("README.md"), StandardCharsets.UTF_8).replaceAll("\\s+", " ");
    }

    @Test
    void thePatternCountsOnlyWhenTrackAllBranchesIsOff() throws IOException {
        String readme = readme();
        String form = form();
        assertAll(
                () -> assertTrue(readme.contains("Regex for the branches that count when **Track All Branches** is off."),
                        "README"),
                () -> assertTrue(form.contains("Regex for the branches that count in the four DORA metrics when Track All "
                        + "Branches is unchecked"), "the form"));
    }

    @Test
    void thePatternHasToMatchTheWholeBranchName() throws IOException {
        String readme = readme();
        String form = form();
        assertAll(
                () -> assertTrue(readme.contains("the pattern has to match the whole name, so use `release/.*` rather than "
                        + "`release`."), "README"),
                () -> assertTrue(form.contains("The pattern has to match the whole branch name, so use 'release/.*' for "
                        + "'release/1.2'."), "the form"));
    }
}
