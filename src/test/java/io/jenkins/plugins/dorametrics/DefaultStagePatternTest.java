package io.jenkins.plugins.dorametrics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the default Production Stage Pattern counts as a deploy to production, and what it leaves out. */
class DefaultStagePatternTest {

    private static final List<String> PRODUCTION = List.of(
            "Deploy to production", "Deploy to prod", "deploy-prod", "deploy_prod", "deployProd", "Deploy to prod-eu");

    private static final List<String> NOT_PRODUCTION = List.of(
            "Deploy to pre-production", "preprod", "pre-prod", "non-prod", "nonprod", "Deploy product docs to staging");

    /** Names a team means as a deploy to production, and the default counts. */
    private static final List<String> COUNTED = List.of(
            "Deploy to production",
            "Deploy to Production",
            "Deploy to PROD",
            "DEPLOY TO PRODUCTION",
            "deploy-prod",
            "Deploy prod",
            "Deploy to prod-eu",
            "Deploy to production (eu-west-1)",
            "Deploy: Production",
            "Deployment to Production",
            "Deploying to production",
            "Blue-green deploy to production",
            "Canary deploy to prod",
            "Redeploy prod",
            "Deploy product catalog to production",
            "🚀 Deploy to production",
            "Deploy to production ✅",
            "Deploy to production\nnow",
            "Production deploy",
            "Prod deploy",
            "PROD - Deploy",
            "Deploy to prd",
            "Deploy to live",
            "Promote to prod",
            "Rollout to production",
            "Ship to prod",
            "Deploy auf Produktion",
            "Deploy in productie",
            "Deploy naar productie",
            "Deploy till produktion",
            "Deploy in produzione",
            "Deploy a producción",
            "Deploy em produção",
            "Deploy to staging, then prod");

    /** Names that are no deploy to production, and the default leaves out: other places, checks around a deploy, plans and rollbacks. */
    private static final List<String> LEFT_OUT = List.of(
            "Deploy to staging",
            "Deploy to dev",
            "Deploy to UAT",
            "Deploy to pre-production",
            "Deploy to Pre-Production",
            "Deploy to preprod",
            "Deploy to pre prod",
            "Deploy to pre.prod",
            "Deploy to non-prod",
            "Deploy to nonprod",
            "Deploy to Non Production",
            "Deploy product docs to staging",
            "Deploy products",
            "Deploy to prod-like",
            "Deploy to production-like",
            "Deploy to perf (prod mirror)",
            "Undeploy from production",
            "Pre-deploy checks (prod)",
            "Post-deploy smoke test prod",
            "Approve deploy to production",
            "Terraform plan deploy prod",
            "Rollback: Deploy to production",
            "Rollback production",
            "Verify production deploy",
            "Build",
            "Unit tests",
            "Deliver to staging",
            "Deploy deliverables",
            "Release notes",
            "Release build",
            "Deploy olive app to staging",
            "Live tests",
            "Publish release to production registry",
            "Promote image",
            "Build Production Release",
            "Notify prod deploy channel");

    /** Names a team may mean as a deploy to production that the default misses, as README says. */
    private static final List<String> MISSED = List.of(
            "Release to production",
            "Déploiement en production",
            "Bereitstellung in Produktion",
            "本番デプロイ",
            "Deploy to pre-prod and prod",
            "Deploy",
            "prod-eu");

    @Test
    void theDefaultGivesTheAnswerExpectedOfEachName() {
        Pattern pattern = Pattern.compile(DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
        List<String> wrong = new ArrayList<>();
        for (String name : COUNTED) {
            if (!pattern.matcher(name).matches()) {
                wrong.add("missed " + name);
            }
        }
        for (String name : LEFT_OUT) {
            if (pattern.matcher(name).matches()) {
                wrong.add("matched " + name);
            }
        }
        for (String name : MISSED) {
            if (pattern.matcher(name).matches()) {
                wrong.add("now matches " + name + ", so README no longer needs to list it");
            }
        }
        assertEquals(List.of(), wrong, DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
    }

    /** Names a team means as a deploy to production, written after the default was chosen and not used to choose it. */
    private static final List<String> FRESH_PRODUCTION = List.of(
            "Deploy to Prod (us-east-1)", "Prod Deploy", "PROD: deploy", "deploy_prod", "deployProd", "Deploy-Production-EU",
            "Release to production", "Promote to prod", "Rollout prod", "Production release", "Ship to prod", "Deploy (prod)",
            "Deploy to production cluster", "Helm deploy prod", "Deploy prd", "deploy:prod", "Deploy Production",
            "K8s deploy (production)", "Deploy to live", "Release v1.2.3 to production", "Deploy hotfix to prod",
            "Production Deployment", "Deploy to production - canary", "Deploy to production/eu", "Go live",
            "Terraform apply prod", "Publish to production", "Deploy to prod-us-east-1", "Deploy to PRD-EU",
            "Deploy to production us-east-1 and eu-west-1");

    /** Names that are no deploy to production, written the same way, most of them with both words. */
    private static final List<String> FRESH_OTHER = List.of(
            "Deploy to staging", "Deploy to QA", "Deploy to dev", "Deploy to pre-production", "Deploy to Pre Prod",
            "Deploy to non-production", "Deploy to UAT", "Undeploy prod", "Post-deploy checks prod", "Prod smoke tests",
            "Approve production deploy", "Wait for prod deploy approval", "Plan prod deploy", "Verify prod deployment",
            "Rollback production", "Deploy release notes to wiki", "Release notes for production",
            "Build release artifact for prod", "Build Production Release", "Backup prod database before deploy",
            "Production readiness check before deploy", "Smoke test prod after deploy", "Prod deploy dry-run",
            "Deploy productivity tools", "Deploy liveness probe to staging", "Promote to staging", "Release to QA",
            "Deploy feature flags (product)", "Notify prod deploy channel", "Tag release for production");

    @Test
    void onNamesNotUsedToChooseItTheDefaultMissesAndMatchesWhatReadmeSays() {
        Pattern pattern = Pattern.compile(DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
        List<String> missed = new ArrayList<>();
        for (String name : FRESH_PRODUCTION) {
            if (!pattern.matcher(name).matches()) {
                missed.add(name);
            }
        }
        List<String> matched = new ArrayList<>();
        for (String name : FRESH_OTHER) {
            if (pattern.matcher(name).matches()) {
                matched.add(name);
            }
        }
        // a name that says release or publish but not deploy, and one that says neither, such as Go live
        assertEquals(List.of("Release to production", "Production release", "Release v1.2.3 to production", "Go live",
                "Terraform apply prod", "Publish to production"), missed);
        // checks and steps around a deploy that say both words
        assertEquals(List.of("Backup prod database before deploy", "Production readiness check before deploy",
                "Smoke test prod after deploy", "Prod deploy dry-run"), matched);
    }

    @Test
    void theDefaultReadsFewCharactersOfAnyLongName() {
        Pattern pattern = Pattern.compile(DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
        String[] words = {"deploy", "prod", "pre", "pre-", "non-", "un", "post-", "release", "live", " ", "-", "x", "production",
                "uct", "like", "d", "p", "\n", "deploy prod ", "promot", "roll-out", "ship", "verify", "plan ", "notify ", "notif"};
        List<String> names = new ArrayList<>();
        for (String word : words) {
            names.add(word.repeat(256).substring(0, 256));
        }
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < 3000; i++) {
            StringBuilder name = new StringBuilder();
            while (name.length() < 256) {
                name.append(words[random.nextInt(words.length)]);
            }
            names.add(name.substring(0, 256));
        }
        long most = 0;
        for (String name : names) {
            long[] reads = new long[1];
            CharSequence counted = new CharSequence() {
                @Override
                public char charAt(int index) {
                    reads[0]++;
                    return name.charAt(index);
                }

                @Override
                public int length() {
                    return name.length();
                }

                @Override
                public CharSequence subSequence(int start, int end) {
                    return name.subSequence(start, end);
                }

                @Override
                public String toString() {
                    return name;
                }
            };
            pattern.matcher(counted).matches();
            most = Math.max(most, reads[0]);
        }
        // a hundredth of what the store lets the test of one name read
        assertTrue(most < 10_000, "the most characters read of a name of 256: " + most);
    }

    @Test
    void theDefaultMatchesDeploysToProductionAndLeavesOutPreProductionAndNonProduction() {
        Pattern pattern = Pattern.compile(DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
        List<String> wrong = new ArrayList<>();
        for (String name : PRODUCTION) {
            if (!pattern.matcher(name).matches()) {
                wrong.add("missed " + name);
            }
        }
        for (String name : NOT_PRODUCTION) {
            if (pattern.matcher(name).matches()) {
                wrong.add("matched " + name);
            }
        }
        for (String name : List.of("Deploy to preprod", "Deploy to non-prod", "Deploy to Non Production", "Deploy to nonprod")) {
            if (pattern.matcher(name).matches()) {
                wrong.add("matched " + name);
            }
        }
        assertEquals(List.of(), wrong, DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN);
    }

    @Test
    void theFormOffersTheSameDefault() throws IOException {
        try (InputStream in = DoraGlobalConfiguration.class.getResourceAsStream("DoraGlobalConfiguration/config.jelly")) {
            String jelly = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(jelly.contains("<f:textbox default=\"" + DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN + "\"/>"), jelly);
        }
    }
}
