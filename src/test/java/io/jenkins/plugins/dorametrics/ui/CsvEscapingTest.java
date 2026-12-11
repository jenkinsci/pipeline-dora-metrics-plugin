package io.jenkins.plugins.dorametrics.ui;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spreadsheets in many locales split CSV on semicolons, so a value with one in it has to be
 * quoted like one with a comma, or the text after it lands in a cell of its own, where the
 * guard against a leading "=" never looked. A tab is a separator too when a spreadsheet is told
 * to split on tabs. A spreadsheet that trims spaces on import reads a formula behind leading
 * spaces, and one that drops a leading NUL reads the formula behind it, so the guard looks past
 * leading spaces and control characters.
 */
class CsvEscapingTest {

    @Test
    void escapeCsvNull() {
        assertEquals("", DoraApiAction.escapeCsv(null));
    }

    @Test
    void escapeCsvSimple() {
        assertEquals("simple", DoraApiAction.escapeCsv("simple"));
    }

    @Test
    void escapeCsvComma() {
        assertEquals("\"has,comma\"", DoraApiAction.escapeCsv("has,comma"));
    }

    @Test
    void escapeCsvQuotes() {
        assertEquals("\"has\"\"quote\"", DoraApiAction.escapeCsv("has\"quote"));
    }

    @Test
    void escapeCsvFormulaInjection() {
        assertEquals("'=formula", DoraApiAction.escapeCsv("=formula"));
        assertEquals("'+dangerous", DoraApiAction.escapeCsv("+dangerous"));
        assertEquals("'-negative", DoraApiAction.escapeCsv("-negative"));
        assertEquals("'@mention", DoraApiAction.escapeCsv("@mention"));
    }

    @Test
    void escapeCsvNewlines() {
        assertEquals("\"has\nnewline\"", DoraApiAction.escapeCsv("has\nnewline"));
    }

    @Test
    void aValueWithASemicolonIsQuoted() {
        assertEquals("\"a;=1+1\"", DoraApiAction.escapeCsv("a;=1+1"));
        assertEquals("\"release;1\"", DoraApiAction.escapeCsv("release;1"));
    }

    @Test
    void aLeadingLineFeedIsPrefixed() {
        assertEquals("\"'\n=1+1\"", DoraApiAction.escapeCsv("\n=1+1"));
    }

    @Test
    void leadingFullWidthSignsArePrefixed() {
        assertAll(
                () -> assertEquals("'\uFF1D1+1", DoraApiAction.escapeCsv("\uFF1D1+1")),
                () -> assertEquals("'\uFF0B1", DoraApiAction.escapeCsv("\uFF0B1")),
                () -> assertEquals("'\uFF0D1", DoraApiAction.escapeCsv("\uFF0D1")),
                () -> assertEquals("'\uFF20SUM(1)", DoraApiAction.escapeCsv("\uFF20SUM(1)")));
    }

    @Test
    void plainValuesAreLeftAlone() {
        assertEquals("main", DoraApiAction.escapeCsv("main"));
        assertEquals("'=1+1", DoraApiAction.escapeCsv("=1+1"));
    }

    @Test
    void aFormulaBehindLeadingSpacesIsPrefixed() {
        assertAll(
                () -> assertEquals("' =1+102", DoraApiAction.escapeCsv(" =1+102")),
                () -> assertEquals("'   +1", DoraApiAction.escapeCsv("   +1")),
                () -> assertEquals("'  -1+114", DoraApiAction.escapeCsv("  -1+114")),
                () -> assertEquals("' @SUM(1)", DoraApiAction.escapeCsv(" @SUM(1)")),
                () -> assertEquals("' \uFF1D1+1", DoraApiAction.escapeCsv(" \uFF1D1+1")),
                // no-break space, ideographic space, and spaces before a tab, which is quoted
                () -> assertEquals("'\u00A0=1+103", DoraApiAction.escapeCsv("\u00A0=1+103")),
                () -> assertEquals("'\u3000=1", DoraApiAction.escapeCsv("\u3000=1")),
                () -> assertEquals("\"'  \t=1\"", DoraApiAction.escapeCsv("  \t=1")),
                // and quoted as before when it holds a separator
                () -> assertEquals("\"' =1,2\"", DoraApiAction.escapeCsv(" =1,2")));
    }

    @Test
    void leadingTabsAndLineBreaksArePrefixedAsBefore() {
        assertAll(
                () -> assertEquals("\"'\t=1\"", DoraApiAction.escapeCsv("\t=1")),
                () -> assertEquals("\"'\tmain\"", DoraApiAction.escapeCsv("\tmain")),
                () -> assertEquals("\"'\r=1\"", DoraApiAction.escapeCsv("\r=1")));
    }

    @Test
    void aFormulaBehindControlCharactersIsPrefixed() {
        assertAll(
                () -> assertEquals("'\u0000=1+1", DoraApiAction.escapeCsv("\u0000=1+1")),
                () -> assertEquals("'\u0000\u0000+1", DoraApiAction.escapeCsv("\u0000\u0000+1")),
                () -> assertEquals("'\u0001-1", DoraApiAction.escapeCsv("\u0001-1")),
                () -> assertEquals("'\u0007@SUM(1)", DoraApiAction.escapeCsv("\u0007@SUM(1)")),
                () -> assertEquals("'\u001B\uFF1D1", DoraApiAction.escapeCsv("\u001B\uFF1D1")),
                () -> assertEquals("'\u001F=1", DoraApiAction.escapeCsv("\u001F=1")),
                () -> assertEquals("'\u007F=1", DoraApiAction.escapeCsv("\u007F=1")),
                () -> assertEquals("'\u0085=1", DoraApiAction.escapeCsv("\u0085=1")),
                () -> assertEquals("'\u009F=1", DoraApiAction.escapeCsv("\u009F=1")),
                // controls and spaces mixed
                () -> assertEquals("' \u0000 =1", DoraApiAction.escapeCsv(" \u0000 =1")),
                () -> assertEquals("'\u0000\u00A0\u0001\u3000+1", DoraApiAction.escapeCsv("\u0000\u00A0\u0001\u3000+1")),
                () -> assertEquals("'\u000B\u0000 \u000C-1", DoraApiAction.escapeCsv("\u000B\u0000 \u000C-1")),
                // and quoted when it holds a separator or a line break
                () -> assertEquals("\"'\u0000=1,2\"", DoraApiAction.escapeCsv("\u0000=1,2")),
                () -> assertEquals("\"'\u0000\r=1\"", DoraApiAction.escapeCsv("\u0000\r=1")),
                () -> assertEquals("\"'\u0000\t=1\"", DoraApiAction.escapeCsv("\u0000\t=1")));
    }

    @Test
    void controlCharactersBeforeOrdinaryTextChangeNothing() {
        assertAll(
                () -> assertEquals("\u0000main", DoraApiAction.escapeCsv("\u0000main")),
                () -> assertEquals("\u0007 12", DoraApiAction.escapeCsv("\u0007 12")),
                () -> assertEquals("\u0000", DoraApiAction.escapeCsv("\u0000")),
                () -> assertEquals("a\u0000=1", DoraApiAction.escapeCsv("a\u0000=1")));
    }

    @Test
    void aValueWithATabIsQuoted() {
        assertAll(
                () -> assertEquals("\"x\t=1+1\"", DoraApiAction.escapeCsv("x\t=1+1")),
                () -> assertEquals("\"a\tb\"", DoraApiAction.escapeCsv("a\tb")),
                () -> assertEquals("\"main\t\"", DoraApiAction.escapeCsv("main\t")),
                () -> assertEquals("\"a\t\"\"b\"\"\"", DoraApiAction.escapeCsv("a\t\"b\"")),
                // a leading tab is prefixed as before, and quoted now
                () -> assertEquals("\"'\t =1+1\"", DoraApiAction.escapeCsv("\t =1+1")));
    }

    @Test
    void spacesBeforeOrdinaryTextChangeNothing() {
        assertAll(
                () -> assertEquals(" main", DoraApiAction.escapeCsv(" main")),
                () -> assertEquals("\u00A0release", DoraApiAction.escapeCsv("\u00A0release")),
                () -> assertEquals(" 12", DoraApiAction.escapeCsv(" 12")),
                () -> assertEquals("   ", DoraApiAction.escapeCsv("   ")),
                () -> assertEquals("", DoraApiAction.escapeCsv("")),
                () -> assertEquals("a =1", DoraApiAction.escapeCsv("a =1")),
                () -> assertEquals("\"a, =1\"", DoraApiAction.escapeCsv("a, =1")));
    }

    @Test
    void negativeNumbersArePrefixedAsBefore() {
        assertEquals("'-1", DoraApiAction.escapeCsv("-1"));
        assertEquals("'-12.5", DoraApiAction.escapeCsv("-12.5"));
        assertEquals("12", DoraApiAction.escapeCsv("12"));
    }

    /** Release 72's escaping, which looked only at the first character. */
    private static String escaped72(String value) {
        if (value == null) return "";
        if (value.length() > 0 && "=+-@\t\r\n\uFF1D\uFF0B\uFF0D\uFF20".indexOf(value.charAt(0)) >= 0) {
            value = "'" + value;
        }
        if (value.contains(",") || value.contains(";") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    /**
     * Compared with release 72 are only values that hold no tab and do not start with a space or a
     * control character. The others are escaped differently on purpose, as the tests above show.
     */
    @Test
    void aValueWithNoTabAndNoLeadingSpaceOrControlIsEscapedAsBefore() {
        String alphabet = "=+-@\t\r\n\uFF1D\uFF0B\uFF0D\uFF20 \u00A0\u3000\u0000\u0007\u001F\u0085aZ09.,;\"'é😀";
        Random random = new Random(11);
        int compared = 0;
        for (int n = 0; n < 40_000; n++) {
            StringBuilder value = new StringBuilder();
            for (int length = random.nextInt(6); length > 0; length--) {
                value.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            String text = value.toString();
            if (text.contains("\t") || !text.isEmpty() && (text.charAt(0) == ' ' || text.charAt(0) == '\u00A0'
                    || text.charAt(0) == '\u3000' || Character.isISOControl(text.charAt(0)))) {
                continue;
            }
            assertEquals(escaped72(text), DoraApiAction.escapeCsv(text), text);
            compared++;
        }
        assertTrue(compared > 25_000, "compared " + compared);
        assertEquals("", DoraApiAction.escapeCsv(null));
    }
}
