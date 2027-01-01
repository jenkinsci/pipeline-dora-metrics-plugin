package io.jenkins.plugins.dorametrics.util;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeriodTest {

    private static final long NOW = Instant.parse("2026-03-10T12:00:00Z").toEpochMilli();

    @Test
    void aYearTooLargeForTheClockIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> Period.of(null, "+300000000-01-01", "+300000000-01-02", "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> Period.of(null, "2026-01-01", "+999999999-12-31", "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> Period.of(null, "10000-01-01", "10000-01-02", "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> Period.of(null, "0000-01-01", "2026-01-02", "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class,
                () -> Period.of(null, "-0001-01-01", "2026-01-02", "UTC", 30, NOW));
    }

    @Test
    void aRangeGivenOnlyInPartIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Period.of(null, "2026-03-01", null, "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class, () -> Period.of(null, "", "2026-03-01", "UTC", 30, NOW));
        assertThrows(IllegalArgumentException.class, () -> Period.of(null, "2026-03-01", "March", "UTC", 30, NOW));
    }

    @Test
    void daysAreAWindowEndingNow() {
        Period p = Period.of("7", null, null, "UTC", 30, NOW);
        assertEquals(7, p.days);
        assertEquals(NOW, p.toMs);
        assertEquals(NOW - 7 * 86_400_000L, p.fromMs);
    }

    @Test
    void anEndInTheFutureStopsAtToday() {
        Period p = Period.of(null, "2026-03-08", "2026-04-30", "UTC", 30, NOW);
        assertEquals(LocalDate.parse("2026-03-08"), p.firstDay);
        assertEquals(LocalDate.parse("2026-03-10"), p.lastDay);
        assertEquals(3, p.days);
    }

    @Test
    void aRangeWhollyInTheFutureIsRefused() {
        // it would answer for today under another name
        BadParameterException e = assertThrows(BadParameterException.class,
                () -> Period.of(null, "2026-05-01", "2026-05-03", "UTC", 30, NOW));
        assertEquals("from", e.parameter);
        assertEquals("from, 2026-05-01, is after today, 2026-03-10 in UTC. A range has to start by today.", e.getMessage());
        // today is the viewer's, so the 11th is already today in Auckland
        assertEquals(1, Period.of(null, "2026-03-11", "2026-03-11", "Pacific/Auckland", 30, NOW).days);
        assertThrows(BadParameterException.class, () -> Period.of(null, "2026-03-11", "2026-03-11", "UTC", 30, NOW));
    }

    @Test
    void todayFollowsTheViewersZone() {
        // 12:00 UTC on the 10th is already the 11th in Auckland
        Period p = Period.of(null, "2026-03-09", "2026-03-20", "Pacific/Auckland", 30, NOW);
        assertEquals(LocalDate.parse("2026-03-11"), p.lastDay);
    }

    @Test
    void aReversedRangeIsRefused() {
        BadParameterException e = assertThrows(BadParameterException.class,
                () -> Period.of(null, "2026-03-05", "2026-03-01", "UTC", 30, NOW));
        assertEquals("from", e.parameter);
        assertEquals("from, 2026-03-05, is after to, 2026-03-01. Give the earlier date as from.", e.getMessage());
        assertEquals(1, Period.of(null, "2026-03-05", "2026-03-05", "UTC", 30, NOW).days);
    }

    @Test
    void aDateThatDidNotExistInTheViewersZoneIsRefused() {
        BadParameterException e = assertThrows(BadParameterException.class,
                () -> Period.of(null, "2011-12-30", "2011-12-30", "Pacific/Apia", 30, NOW));
        assertEquals("from", e.parameter);
    }

    @Test
    void aRangeIsCappedAtTenYears() {
        Period p = Period.of(null, "0001-01-01", "2026-03-10", "UTC", 30, NOW);
        assertEquals(3650, p.days);
        assertEquals(LocalDate.parse("2026-03-10"), p.lastDay);
    }

    @Test
    void anUnknownZoneIsRefusedAndNoZoneIsTheServers() {
        for (String tz : new String[] {"Nope/Zone", "IST", "PST", "ist", "+5:30", "Etc/Unknown"}) {
            BadParameterException e = assertThrows(BadParameterException.class, () -> Period.of("7", null, null, tz, 30, NOW), tz);
            assertEquals("tz", e.parameter);
            assertEquals("tz " + tz + " is not a time zone. Use a region such as Europe/Paris, an offset such as +05:30, "
                    + "which is %2B05:30 in a URL, or UTC, not an abbreviation.", e.getMessage());
        }
        // refused before the dates are read, so the zone is what the message is about
        assertEquals("tz", assertThrows(BadParameterException.class,
                () -> Period.of(null, "2026-03-01", null, "IST", 30, NOW)).parameter);
        assertEquals(ZoneId.systemDefault(), Period.of("7", null, null, null, 30, NOW).zone);
        assertEquals(ZoneId.systemDefault(), Period.of("7", null, null, "", 30, NOW).zone);
        assertEquals(ZoneId.of("+05:30"), Period.of("7", null, null, "+05:30", 30, NOW).zone);
        assertEquals(ZoneId.of("UTC"), Period.of("7", null, null, "UTC", 30, NOW).zone);
    }

    @Test
    void anOffsetWhosePlusArrivedAsASpaceIsThatOffset() {
        // tz=+05:30 left unencoded in a URL reaches the server as " 05:30"
        assertEquals(ZoneId.of("+05:30"), Period.of("7", null, null, " 05:30", 30, NOW).zone);
        assertEquals(ZoneId.of("+14:00"), Period.of("7", null, null, " 14:00", 30, NOW).zone);
        assertEquals(ZoneId.of("+05:00"), Period.of("7", null, null, " 05", 30, NOW).zone);
        assertEquals(ZoneId.of("-03:00"), Period.of("7", null, null, "-03:00", 30, NOW).zone);
        Period range = Period.of(null, "2026-03-01", "2026-03-02", " 05:30", 30, NOW);
        assertEquals(LocalDate.parse("2026-03-01").atStartOfDay(ZoneId.of("+05:30")).toInstant().toEpochMilli(), range.fromMs);
        // only a space before a digit, and what follows must still be an offset
        for (String tz : new String[] {" 5:30", "  05:30", " Europe/Paris", " ", "05:30"}) {
            BadParameterException e = assertThrows(BadParameterException.class, () -> Period.of("7", null, null, tz, 30, NOW), tz);
            assertEquals("tz", e.parameter);
            assertEquals("tz " + BadParameterException.shown(tz) + " is not a time zone. Use a region such as Europe/Paris, "
                    + "an offset such as +05:30, which is %2B05:30 in a URL, or UTC, not an abbreviation.", e.getMessage());
        }
    }

    @Test
    void aZoneInTheWrongCaseIsNamedAsJavaKnowsIt() {
        String[][] cases = {
            {"utc", "UTC"}, {"Utc", "UTC"}, {"gmt", "GMT"}, {"europe/paris", "Europe/Paris"},
            {"EUROPE/PARIS", "Europe/Paris"}, {"asia/kolkata", "Asia/Kolkata"}, {"etc/gmt+5", "Etc/GMT+5"},
        };
        for (String[] c : cases) {
            BadParameterException e = assertThrows(BadParameterException.class, () -> Period.of("7", null, null, c[0], 30, NOW), c[0]);
            assertEquals("tz", e.parameter);
            assertEquals("tz " + c[0] + " is not a time zone. Zone ids are case sensitive, use " + c[1] + ".", e.getMessage());
            assertEquals(ZoneId.of(c[1]), Period.of("7", null, null, c[1], 30, NOW).zone);
        }
    }

    @Test
    void aMissingDateAndAMalformedOneAreToldApart() {
        String dates = " from and to must both be dates, as YYYY-MM-DD.";
        BadParameterException missing = assertThrows(BadParameterException.class,
                () -> Period.of(null, "2026-03-01", null, "UTC", 30, NOW));
        assertEquals("to", missing.parameter);
        assertEquals("to is missing." + dates, missing.getMessage());
        assertEquals("from is missing." + dates,
                assertThrows(BadParameterException.class, () -> Period.of(null, "", "2026-03-01", "UTC", 30, NOW)).getMessage());
        assertEquals("to is not a date: March." + dates,
                assertThrows(BadParameterException.class, () -> Period.of(null, "2026-03-01", "March", "UTC", 30, NOW)).getMessage());
        BadParameterException far = assertThrows(BadParameterException.class,
                () -> Period.of(null, "+10000-01-01", "+10000-01-02", "UTC", 30, NOW));
        assertEquals("from", far.parameter);
        assertEquals("from is out of range: +10000-01-01. The year goes from 1 to 9999." + dates, far.getMessage());
        // five digits without a sign is not an ISO date at all
        assertEquals("from is not a date: 10000-01-01." + dates,
                assertThrows(BadParameterException.class, () -> Period.of(null, "10000-01-01", "10000-01-02", "UTC", 30, NOW))
                        .getMessage());
    }

    @Test
    void aValueInAMessageCarriesNoMarkupAndNoLineBreak() {
        BadParameterException e = assertThrows(BadParameterException.class,
                () -> Period.of(null, null, null, "<img src=x onerror=alert(1)>\nX-Injected: 1", 30, NOW));
        // cut after 40 characters, each one that is not plain text as an escape
        assertTrue(e.getMessage().startsWith("tz \\u003cimg\\u0020src\\u003dx\\u0020onerror\\u003dalert\\u00281\\u0029"
                + "\\u003e\\u000aX-Injected:... is not a time zone. "), e.getMessage());
        assertTrue(e.getMessage().chars().allMatch(c -> c >= ' ' && c < 127 && c != '<' && c != '>' && c != '"'), e.getMessage());
        assertEquals("to is not a date: 2026-03-01\\u0020." + " from and to must both be dates, as YYYY-MM-DD.",
                assertThrows(BadParameterException.class, () -> Period.of(null, "2026-03-01", "2026-03-01 ", "UTC", 30, NOW))
                        .getMessage());
    }
}
