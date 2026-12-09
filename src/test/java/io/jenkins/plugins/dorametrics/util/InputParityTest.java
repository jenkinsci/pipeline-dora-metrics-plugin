package io.jenkins.plugins.dorametrics.util;

import org.junit.jupiter.api.Test;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Every value the parsers accept is read exactly as a lenient reader reads it, one that never
 * refuses: it clamps a number below 1, uses the default for one it cannot read, swaps a reversed
 * range, moves a future start to today and counts an unknown zone as the server's. And every value
 * the parsers refuse is one the lenient reader had to change or replace. So refusing what has no
 * meaning changes no answer to a request that had one. The one value read differently on purpose is
 * an offset whose + arrived as a space, which the lenient reader took for an unknown zone.
 */
class InputParityTest {

    private static final long DAY_MS = 86_400_000L;

    /** Several moments to read at, a daylight saving change and the last millisecond of a year among them. */
    private static final long[] NOWS = {
        Instant.parse("2026-03-10T12:00:00Z").toEpochMilli(),
        Instant.parse("2026-03-29T00:30:00Z").toEpochMilli(),
        Instant.parse("2026-10-25T23:30:00Z").toEpochMilli(),
        Instant.parse("2026-12-31T23:59:59.999Z").toEpochMilli(),
        Instant.parse("2024-02-29T10:00:00Z").toEpochMilli(),
    };

    private static final String[] ZONES = {
        null, "", "UTC", "Z", "GMT", "Europe/Paris", "Asia/Kolkata", "Pacific/Kiritimati", "Pacific/Pago_Pago",
        "America/New_York", "Australia/Lord_Howe", "+05:30", "-12:00", "GMT+3", "UTC+01:00", "Etc/GMT+5",
    };

    /** What a period is, for comparing two readings of it. */
    private record Reading(long fromMs, long toMs, int days, ZoneId zone) {
        static Reading of(Period p) {
            return new Reading(p.fromMs, p.toMs, p.days, p.zone);
        }
    }

    @Test
    void everyNumberOfDaysThatIsReadIsReadTheSame() {
        List<String> values = new ArrayList<>();
        for (int n = 1; n <= 4000; n++) {
            values.add(Integer.toString(n));
        }
        // the forms Integer.parseInt reads besides plain digits
        values.addAll(List.of("+7", "007", "+0030", "2147483647", "99999", "٧", "９０"));
        for (long now : NOWS) {
            for (String days : values) {
                Reading lenient = lenient(days, null, null, "UTC", 30, now);
                assertEquals(lenient, Reading.of(Period.of(days, null, null, "UTC", 30, now)), days);
            }
        }
    }

    @Test
    void whatIsRefusedHadNoMeaningToTheLenientReader() {
        for (String days : new String[] {"0", "-1", "-0", "+0", "abc", "7d", "30.5", " 7", "7 ", "+", "-99999999999"}) {
            assertRefused(() -> Period.of(days, null, null, "UTC", 30, NOWS[0]), "days");
            boolean readAsGiven;
            try {
                readAsGiven = Integer.parseInt(days) >= 1;
            } catch (NumberFormatException e) {
                readAsGiven = false;
            }
            assertFalse(readAsGiven, days + " was read as given, so it may not be refused");
        }
        for (String limit : new String[] {"0", "-3", "all", "1.5", " 2"}) {
            assertRefused(() -> DurationFormatter.parseLimit(limit, 10, 100), "limit");
            assertTrue(lenientLimit(limit, 10, 100) != parsedOrMinusOne(limit), limit);
        }
        for (String tz : new String[] {"IST", "PST", "EST", "utc", "Europe/paris", "+5:30", "Etc/Unknown", "Mars/Olympus"}) {
            assertRefused(() -> Period.of("7", null, null, tz, 30, NOWS[0]), "tz");
            assertTrue(isUnknownZone(tz), tz + " is a zone, so it may not be refused");
        }
        LocalDate today = LocalDate.of(2026, 3, 10);
        assertRefused(() -> Period.of(null, today.minusDays(1).toString(), today.minusDays(5).toString(), "UTC", 30, NOWS[0]), "from");
        assertRefused(() -> Period.of(null, today.plusDays(1).toString(), today.plusDays(5).toString(), "UTC", 30, NOWS[0]), "from");
        // more digits than an int holds was the default to the lenient reader, and is now the cap
        assertEquals(30, lenientDays("99999999999", 30));
        assertEquals(3650, DurationFormatter.parseDays("99999999999", 30));
    }

    private static final int[] OFFSETS = {-4000, -3651, -3650, -3649, -400, -366, -30, -7, -1, 0, 1, 2, 30};

    @Test
    void everyRangeThatIsReadIsReadTheSame() {
        int read = 0;
        for (long now : NOWS) {
            for (String tz : ZONES) {
                LocalDate today = Instant.ofEpochMilli(now).atZone(zone(tz)).toLocalDate();
                for (int f : OFFSETS) {
                    for (int t : OFFSETS) {
                        if (t < f || f > 0) continue;
                        String from = today.plusDays(f).toString();
                        String to = today.plusDays(t).toString();
                        Reading lenient = lenient(null, from, to, tz, 30, now);
                        String label = from + ".." + to + " " + tz + " at " + Instant.ofEpochMilli(now);
                        assertEquals(lenient, Reading.of(Period.of(null, from, to, tz, 30, now)), label);
                        // days is ignored when a range is given, by both
                        assertEquals(lenient, Reading.of(Period.of("abc", from, to, tz, 30, now)), label);
                        read++;
                    }
                }
            }
        }
        assertTrue(read > 3000, "ranges compared: " + read);
    }

    @Test
    void aReversedRangeOrOneStartingAfterTodayIsRefused() {
        int refused = 0;
        for (long now : NOWS) {
            for (String tz : ZONES) {
                LocalDate today = Instant.ofEpochMilli(now).atZone(zone(tz)).toLocalDate();
                for (int f : OFFSETS) {
                    for (int t : OFFSETS) {
                        if (t >= f && f <= 0) continue;
                        // the lenient reader had to swap it or move its start
                        String from = today.plusDays(f).toString();
                        String to = today.plusDays(t).toString();
                        assertRefused(() -> Period.of(null, from, to, tz, 30, now), "from");
                        refused++;
                    }
                }
            }
        }
        assertTrue(refused > 3000, "ranges refused: " + refused);
    }

    private static ZoneId zone(String tz) {
        return tz == null || tz.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(tz);
    }

    @Test
    void everyZoneJavaKnowsIsReadTheSame() {
        List<String> zones = new ArrayList<>(ZoneId.getAvailableZoneIds());
        zones.addAll(List.of("Z", "UTC", "GMT", "UT", "+05:30", "-03", "+14:00", "UTC+01:00", "GMT-02:30"));
        for (long now : NOWS) {
            for (String tz : zones) {
                assertEquals(lenient("7", null, null, tz, 30, now), Reading.of(Period.of("7", null, null, tz, 30, now)), tz);
                assertEquals(lenient(null, "2023-01-01", "2023-01-31", tz, 30, now),
                        Reading.of(Period.of(null, "2023-01-01", "2023-01-31", tz, 30, now)), tz);
            }
        }
        assertTrue(zones.size() > 500, "zones compared: " + zones.size());
    }

    @Test
    void everyLimitThatIsReadIsReadTheSame() {
        for (int max : new int[] {100, 250}) {
            for (int n = 1; n <= 1000; n++) {
                String limit = Integer.toString(n);
                assertEquals(lenientLimit(limit, 10, max), DurationFormatter.parseLimit(limit, 10, max), limit);
            }
            for (String limit : new String[] {null, "", "+5", "005", "2147483647", "٥"}) {
                assertEquals(lenientLimit(limit, 10, max), DurationFormatter.parseLimit(limit, 10, max), limit);
            }
        }
    }

    /** Refused, with a message that starts with the parameter's name. */
    private static void assertRefused(Runnable read, String parameter) {
        try {
            read.run();
            fail("not refused, expected a refusal naming " + parameter);
        } catch (IllegalArgumentException e) {
            assertNotNull(e.getMessage());
            assertTrue(e.getMessage().startsWith(parameter + " ") || e.getMessage().startsWith(parameter + ","), e.getMessage());
        }
    }

    private static boolean isUnknownZone(String tz) {
        try {
            ZoneId.of(tz);
            return false;
        } catch (DateTimeException e) {
            return true;
        }
    }

    private static int parsedOrMinusOne(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // The lenient reader. It never refuses a value it can read at all.

    private static Reading lenient(String daysParam, String fromParam, String toParam, String tzParam,
                                   int defaultDays, long nowMs) {
        ZoneId zone = ZoneId.systemDefault();
        if (tzParam != null && !tzParam.isEmpty()) {
            try {
                zone = ZoneId.of(tzParam);
            } catch (DateTimeException e) {
                // the server's
            }
        }
        LocalDate from = lenientDate(fromParam);
        LocalDate to = lenientDate(toParam);
        boolean range = !isEmpty(fromParam) || !isEmpty(toParam);
        if (range && (from == null || to == null)) {
            throw new IllegalArgumentException("a range given only in part has no reading");
        }
        if (range) {
            if (to.isBefore(from)) {
                LocalDate swap = from;
                from = to;
                to = swap;
            }
            LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
            if (to.isAfter(today)) to = today;
            if (from.isAfter(today)) from = today;
            if (ChronoUnit.DAYS.between(from, to) >= 3650) {
                from = to.minusDays(3650 - 1);
            }
            long start = from.atStartOfDay(zone).toInstant().toEpochMilli();
            long end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
            return new Reading(start, end, (int) ChronoUnit.DAYS.between(from, to) + 1, zone);
        }
        int days = lenientDays(daysParam, defaultDays);
        return new Reading(nowMs - days * DAY_MS, nowMs, days, zone);
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static LocalDate lenientDate(String value) {
        if (isEmpty(value)) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            return date.getYear() < 1 || date.getYear() > 9999 ? null : date;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static int lenientDays(String param, int defaultVal) {
        if (param == null || param.isEmpty()) return defaultVal;
        try {
            int val = Integer.parseInt(param);
            return Math.max(1, Math.min(val, 3650));
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private static int lenientLimit(String param, int defaultVal, int max) {
        if (param == null || param.isEmpty()) return defaultVal;
        try {
            int val = Integer.parseInt(param);
            return Math.max(1, Math.min(val, max));
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }
}
