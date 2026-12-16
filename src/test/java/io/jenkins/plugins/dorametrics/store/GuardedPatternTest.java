package io.jenkins.plugins.dorametrics.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test every stage name and job name goes through, apart from the reads that pick the names. */
class GuardedPatternTest {

    @Test
    void aNameLongerThan256CharactersNeverMatchesEvenWhenThePatternDoes() {
        GuardedPattern any = new GuardedPattern("(?s).*");
        String wide = "🚀";
        assertTrue(any.matches("d".repeat(256)), "256 characters");
        assertFalse(any.matches("d".repeat(257)), "257 characters");
        assertTrue(any.matches("d".repeat(255) + wide), "256 characters as SQL counts them, one of them outside the BMP");
        assertFalse(any.matches("d".repeat(256) + wide), "257 characters as SQL counts them");
    }

    /** About 11 million reads for the pattern below to match, more than one name may take. */
    private static final String COSTLY = "deploy prod" + " deploy".repeat(35);
    private static final String UP_TO_FOUR = "(?i)(?:.*deploy){1,4}.*prod.*";

    @Test
    void aNameThatTakesMoreThanItsReadsNeverMatchesWhateverTheCheckAllowed() {
        GuardedPattern costly = new GuardedPattern(UP_TO_FOUR);
        assertTrue(java.util.regex.Pattern.compile(UP_TO_FOUR).matcher(COSTLY).matches(), "it matches, given the reads");
        for (long allowed : new long[] {GuardedPattern.NAME_READS, 3 * GuardedPattern.NAME_READS, Long.MAX_VALUE}) {
            long[] spent = new long[1];
            assertEquals(GuardedPattern.Answer.GAVE_UP, costly.test(COSTLY, allowed, spent), "with " + allowed + " allowed");
            assertEquals(GuardedPattern.NAME_READS, spent[0], "it takes the reads one name may have");
        }
        assertEquals(GuardedPattern.Answer.GAVE_UP, costly.test(COSTLY), "the background check gets the same answer");
        assertFalse(costly.matches(COSTLY));
    }

    @Test
    void aNameTheAdministratorCheckCannotCoverIsNotTestedAndTakesWhatWasLeft() {
        GuardedPattern costly = new GuardedPattern(UP_TO_FOUR);
        long[] spent = new long[1];
        assertEquals(GuardedPattern.Answer.NOT_TESTED, costly.test(COSTLY, GuardedPattern.NAME_READS - 1, spent));
        assertEquals(GuardedPattern.NAME_READS - 1, spent[0]);
        assertEquals(GuardedPattern.Answer.NOT_TESTED, costly.test("Deploy to prod", 0, spent), "nothing is left for any name");

        long[] few = new long[1];
        assertEquals(GuardedPattern.Answer.MATCH, new GuardedPattern("(?i)deploy.*").test("Deploy to prod", 100, few));
        assertEquals("Deploy to prod".length(), few[0], "a match reads each character once here");
        assertEquals(GuardedPattern.Answer.NOT_TESTED, new GuardedPattern("(?i)deploy.*").test("Deploy to prod", 5, null),
                "fewer reads than the name needs");
        assertEquals(GuardedPattern.Answer.NO_MATCH, new GuardedPattern("(?s).*").test("d".repeat(257), 0, null),
                "a name over the cap never matches, without a read");
    }

    @Test
    void aPatternThatRepeatsMoreThan256TimesOrRepeatsAPartThatReadsNothingIsRefused() {
        String tooMany = "repeats more than 256 times";
        String nothing = "repeats two times or more a part that can match without reading a character";
        String[][] cases = {
            {"x{256}", null}, {"x{257}", tooMany}, {"x{2,300}", tooMany}, {"Deploy(?:$){300000000}x", tooMany},
            {"(?:(?:^){30000}){30000}x", tooMany}, {"(?x)a {300}", tooMany}, {"\\p{L}{300}", tooMany},
            {"(?:^){2}", nothing}, {"(?:^){1,256}", null}, {"(?:^){0,256}", null}, {"(?:^)*", null}, {"(?:^)+", null},
            {"(?:a?){2}", nothing}, {"(?:a|){3}", nothing}, {"(?:a|b){3}", null}, {"(?:(?:)+){2}", nothing},
            {"(?:a(?:)){3}", null}, {"(?=a){2}", nothing}, {"(?<=a){2}", nothing}, {"\\b{2}", nothing}, {"\\b{g}", null},
            {"()\\1{2}", nothing}, {"(?<n>x){3}", null}, {"[a{2}]{3}", null}, {"[\\]{2}]{2}", null}, {"\\Q{999}\\E", null},
            {"\\Q\\E{2}", nothing}, {"\\x{41}{3}", null}, {"(?x)(?: ){2}", nothing}, {"(?x)(?:#c\n){2}", nothing},
            {"(?:^){1}{2}", nothing}, {"(?:x*y*){2}", nothing}, {".*.*(?:(?:){256}){256}x", nothing},
            {"(?i)(?:deploy.*){1,4}prod", null}, {"(?:[a-z]{1,20}-){1,4}", null},
            {io.jenkins.plugins.dorametrics.DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN, null},
        };
        for (String[] c : cases) {
            java.util.regex.Pattern.compile(c[0]);
            assertEquals(c[1], GuardedPattern.repetitionProblem(c[0]), c[0]);
        }
        assertNull(GuardedPattern.repetitionProblem(".*"));
    }

    private static final String WAYS = "has too many ways to match without reading a character";

    /** Patterns people write for a deploy stage, none of which may be refused. */
    private static final String[] REASONABLE = {
            "(?is)(?!.*(pre|non)[-_ .]?prod)(?!.*prod(uction)?[-_ ]?(like|mirror))(?!.*\\b(un|pre|post)[-_ ]?deploy)(?!.*\\b(approv|plan\\b|verif|roll[-_ ]?back|registr|notif))(?=.*(deploy|promot|roll[-_ ]?out|\\bship\\b))(?=.*(prod(?!uct(?!ion|ie))|\\bprd\\b|\\blive\\b)).*",
            "(?i).*deploy.*prod.*",
            "(?i)^deploy[-_ ]to[-_ ]prod(uction)?$",
            "(?i)(deploy|release|promote).*(prod|production|live)",
            "(?i).*\\bprod(uction)?\\b.*",
            "Deploy to production( \\(.*\\))?",
            "(?i)deploy(?:[-_ ]\\w+){0,3}[-_ ]prod.*",
            "(?i)deploy(?:[-_ ]?\\w+){2,4}",
            "(?i)(?:\\w+[-_ ]?){2,5}prod",
            "(?i)(?:[a-z]+[-_ ]){1,3}prod.*",
            "v\\d+(?:\\.\\d+){2}",
            "(?i)deploy.*v?\\d+(\\.\\d*){2}.*prod.*",
            "(?i)(?:\\d{1,3}\\.){3}\\d{1,3}",
            "(?i)deploy.{0,40}prod",
            "(?i)(deploy\\s*){2,}prod",
            "(?i)(?=.*deploy)(?=.*prod).*",
            "(?i)^(?!.*(staging|qa|dev)).*deploy.*$",
            "(?i)deploy[\\s\\S]{0,10}prod",
            "(?i)[a-z]*(?:-[a-z]*){2}prod",
            "(?i)prod(?:-[a-z]{2}(?:-\\d)?){1,3}",
            "(?i)deploy(?:\\W*\\w*){0,2}prod",
            "(?i)^\\s*(?:\\[[^\\]]*\\]\\s*)?(?:deploy|release|promote|ship|roll[-_ ]?out)\\s*(?:to\\s*)?(?:prod|production|prd|live)\\b.*$",
            "(?i)(?:\\W|^)deploy(?:\\W|$).*(?:\\W|^)prod(?:uction)?(?:\\W|$)",
    };

    @Test
    void reasonablePatternsAreAccepted() {
        for (String pattern : REASONABLE) {
            java.util.regex.Pattern.compile(pattern);
            assertNull(GuardedPattern.repetitionProblem(pattern), pattern);
        }
        assertEquals(io.jenkins.plugins.dorametrics.DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN, REASONABLE[0], "the default is first");
    }

    @Test
    void manyPartsInARowThatReadNothingAreRefusedBehindACharacterAndInsideALookaround() {
        String empties = "(?:|)".repeat(26) + "\\z";
        String[][] cases = {
            // a character in front, a flag in front, and inside a lookaround, each 2 to the 26th ways
            {"D" + empties, WAYS}, {"(?i)deploy" + empties, WAYS}, {"(?=" + empties + ").*", WAYS},
            {empties, WAYS}, {"(?:|)".repeat(64) + "\\z", WAYS},
            // 64 ways is the most a run may have
            {"(?:|)".repeat(6) + "\\z", null}, {"(?:|)".repeat(7) + "\\z", WAYS},
            // a character between them starts a new run
            {"(?:|)".repeat(6) + "x" + "(?:|)".repeat(6), null},
            // nested, the ways of a group are those of its parts multiplied
            {"(?:(?:|)(?:|)(?:|))(?:(?:|)(?:|)(?:|))", null}, {"(?:(?:|)(?:|)(?:|))(?:(?:|)(?:|)(?:|))(?:|)", WAYS},
            {"(?:(?:|)(?:|)(?:|)(?:|)(?:|)(?:|)(?:|))x", WAYS}, {"x(?:a|(?:|)(?:|)(?:|)(?:|)(?:|)(?:|)(?:|))", WAYS},
            // the branches of an alternation add up
            {"(?:" + "|".repeat(64) + ")", WAYS}, {"(?:" + "|".repeat(63) + ")", null},
            {"(?:(?:^|^){1,256}){1,256}x", null},
        };
        for (String[] c : cases) {
            java.util.regex.Pattern.compile(c[0]);
            assertEquals(c[1], GuardedPattern.repetitionProblem(c[0]), c[0]);
        }
    }

    /** Lookarounds {@code depth} deep, each opened with {@code open} and holding {@code run}, the innermost ending at the end. */
    private static String nested(String open, int depth, String run) {
        return (open + run).repeat(depth) + "\\z" + ")".repeat(depth);
    }

    @Test
    void lookaroundsInsideEachOtherMultiplyTheWaysOfTheirInsides() {
        String six = "(?:|)".repeat(6);
        String def = io.jenkins.plugins.dorametrics.DoraGlobalConfiguration.DEFAULT_STAGE_PATTERN;
        for (int depth = 2; depth <= 5; depth++) {
            String ahead = nested("(?=", depth, six);
            String[] refused = {ahead + ".*", six + ahead + ".*", nested("(?<=", depth, six) + ".*", nested("(?!", depth, six) + ".*",
                ahead + "?" + def};
            for (String pattern : refused) {
                java.util.regex.Pattern.compile(pattern);
                assertEquals(WAYS, GuardedPattern.repetitionProblem(pattern), "depth " + depth + ": " + pattern);
            }
        }
        String mixed = "(?!" + six + "(?=" + six + "(?!" + six + "(?=" + six + "(?=" + six + "\\z)))))" + ".*";
        assertEquals(WAYS, GuardedPattern.repetitionProblem(mixed), mixed);
        // one deep holds the most a run may have, and one part at each depth stays under it
        assertNull(GuardedPattern.repetitionProblem(nested("(?=", 1, six) + ".*"));
        for (int depth = 1; depth <= 5; depth++) {
            assertNull(GuardedPattern.repetitionProblem(nested("(?=", depth, "(?:|)") + ".*"), "one part, depth " + depth);
        }
    }

    /** The refusal table of an earlier review, each line accepted or refused, with why. */
    private static final String[] TABLE = {
            "accepted (?i).*deploy.*prod.*",
            "accepted (?i)^deploy[-_ ]to[-_ ]prod(uction)?$",
            "accepted (?i)(deploy|release|promote).*(prod|production|live)",
            "accepted (?i).*\\bprod(uction)?\\b.*",
            "accepted Deploy to production( \\(.*\\))?",
            "accepted (?i)deploy(?:[-_ ]\\w+){0,3}[-_ ]prod.*",
            "accepted (?i)deploy(?:[-_ ]?\\w+){2,4}",
            "accepted (?i)(?:\\w+[-_ ]?){2,5}prod",
            "accepted (?i)(?:[a-z]+[-_ ]){1,3}prod.*",
            "accepted v\\d+(?:\\.\\d+){2}",
            "accepted (?i)deploy.*v?\\d+(\\.\\d*){2}.*prod.*",
            "accepted (?i)(?:\\d{1,3}\\.){3}\\d{1,3}",
            "accepted (?i)deploy.{0,40}prod",
            "REFUSED  (?i)deploy.{0,300}prod   -> repeats more than 256 times",
            "REFUSED  .{1,1000}   -> repeats more than 256 times",
            "REFUSED  (?i)deploy(\\s*-?\\s*){2}prod   -> repeats two times or more a part that can match without reading a character",
            "accepted (?i)(deploy\\s*){2,}prod",
            "accepted (?i)(?=.*deploy)(?=.*prod).*",
            "accepted (?i)^(?!.*(staging|qa|dev)).*deploy.*$",
            "accepted (?ix) deploy \\s+ to \\s+ prod  # production deploys",
            "accepted (?i)deploy[\\s\\S]{0,10}prod",
            "accepted (?i)[a-z]*(?:-[a-z]*){2}prod",
            "accepted (?i)prod(?:-[a-z]{2}(?:-\\d)?){1,3}",
            "accepted (?i)deploy(?:\\W*\\w*){0,2}prod",
            "REFUSED  (?i)deploy(?:\\W*\\w*){2}prod   -> repeats two times or more a part that can match without reading a character",
    };

    @Test
    void theEarlierRefusalTableStaysAsItWas() {
        int accepted = 0;
        for (String line : TABLE) {
            String pattern;
            String problem;
            if (line.startsWith("accepted ")) {
                pattern = line.substring("accepted ".length());
                problem = null;
                accepted++;
            } else {
                int arrow = line.lastIndexOf("   -> ");
                pattern = line.substring("REFUSED  ".length(), arrow);
                problem = line.substring(arrow + "   -> ".length());
            }
            java.util.regex.Pattern.compile(pattern);
            assertEquals(problem, GuardedPattern.repetitionProblem(pattern), pattern);
        }
        assertEquals(21, accepted, "21 accepted and 4 refused");
        assertEquals(25, TABLE.length);
    }
}
