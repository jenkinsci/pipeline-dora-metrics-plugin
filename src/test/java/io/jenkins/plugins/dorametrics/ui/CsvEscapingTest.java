package io.jenkins.plugins.dorametrics.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Spreadsheets in many locales split CSV on semicolons, so a value with one in it has to be
 * quoted like one with a comma, or the text after it lands in a cell of its own, where the
 * guard against a leading "=" never looked.
 */
class CsvEscapingTest {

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
}
