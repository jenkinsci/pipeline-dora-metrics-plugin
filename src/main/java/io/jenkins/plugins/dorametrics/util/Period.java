package io.jenkins.plugins.dorametrics.util;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/**
 * The period an API request asks about: either the last {@code days} days, or the calendar
 * days {@code from} to {@code to}, both included, in the viewer's time zone {@code tz}.
 * A value with no meaning is refused with a {@link BadParameterException} that names it. A value
 * that is only too large is capped, and {@link #days} says what was used. A range never runs
 * past today.
 */
public final class Period {

    private static final long DAY_MS = 86_400_000L;
    private static final int MAX_DAYS = 3650;
    // ends every message about a date
    private static final String DATES = " from and to must both be dates, as YYYY-MM-DD.";

    public final long fromMs;
    public final long toMs;
    public final int days;
    public final ZoneId zone;
    public final LocalDate firstDay;
    public final LocalDate lastDay;

    private Period(long fromMs, long toMs, int days, ZoneId zone) {
        this.fromMs = fromMs;
        this.toMs = toMs;
        this.days = days;
        this.zone = zone;
        this.firstDay = Instant.ofEpochMilli(fromMs).atZone(zone).toLocalDate();
        this.lastDay = Instant.ofEpochMilli(toMs).atZone(zone).toLocalDate();
    }

    public static Period of(String daysParam, String fromParam, String toParam, String tzParam,
                            int defaultDays, long nowMs) {
        ZoneId zone = zone(tzParam);
        boolean range = !isEmpty(fromParam) || !isEmpty(toParam);
        if (range) {
            LocalDate from = date("from", fromParam);
            LocalDate to = date("to", toParam);
            if (to.isBefore(from)) {
                throw new BadParameterException("from", "from, " + from + ", is after to, " + to
                        + ". Give the earlier date as from.");
            }
            // days that have not happened yet would only dilute the per-day figures
            LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
            if (to.isAfter(today)) to = today;
            if (from.isAfter(today)) {
                throw new BadParameterException("from", "from, " + from + ", is after today, " + today + " in "
                        + zone.getId() + ". A range has to start by today.");
            }
            if (ChronoUnit.DAYS.between(from, to) >= MAX_DAYS) {
                from = to.minusDays(MAX_DAYS - 1);
            }
            long start = from.atStartOfDay(zone).toInstant().toEpochMilli();
            long end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
            if (start > end) {
                throw new BadParameterException("from", "The date " + from + " did not occur in " + zone.getId()
                        + ". Choose a different date.");
            }
            return new Period(start, end, (int) ChronoUnit.DAYS.between(from, to) + 1, zone);
        }
        int days = DurationFormatter.parseDays(daysParam, defaultDays);
        return new Period(nowMs - days * DAY_MS, nowMs, days, zone);
    }

    private static ZoneId zone(String tz) {
        if (isEmpty(tz)) {
            return ZoneId.systemDefault();
        }
        // a + left unencoded in a query string arrives as a space, and no zone id starts with one
        String id = tz.length() > 1 && tz.charAt(0) == ' ' && tz.charAt(1) >= '0' && tz.charAt(1) <= '9'
                ? "+" + tz.substring(1)
                : tz;
        try {
            return ZoneId.of(id);
        } catch (DateTimeException e) {
            String known = knownIgnoringCase(id);
            if (known != null) {
                throw new BadParameterException("tz", "tz " + BadParameterException.shown(tz) + " is not a time zone. "
                        + "Zone ids are case sensitive, use " + known + ".");
            }
            // abbreviations such as IST are refused too, they can mean more than one zone
            throw new BadParameterException("tz", "tz " + BadParameterException.shown(tz) + " is not a time zone. "
                    + "Use a region such as Europe/Paris, an offset such as +05:30, which is %2B05:30 in a URL, "
                    + "or UTC, not an abbreviation.");
        }
    }

    /** The zone id that differs from {@code tz} only in case, or null. */
    private static String knownIgnoringCase(String tz) {
        for (String id : ZoneId.getAvailableZoneIds()) {
            if (id.equalsIgnoreCase(tz)) {
                return id;
            }
        }
        return null;
    }

    private static boolean isEmpty(String value) {
        return value == null || value.isEmpty();
    }

    private static LocalDate date(String name, String value) {
        if (isEmpty(value)) {
            throw new BadParameterException(name, name + " is missing." + DATES);
        }
        LocalDate date;
        try {
            date = LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new BadParameterException(name, name + " is not a date: " + BadParameterException.shown(value) + "." + DATES);
        }
        // ISO dates allow signed years far beyond what fits in epoch milliseconds
        if (date.getYear() < 1 || date.getYear() > 9999) {
            throw new BadParameterException(name, name + " is out of range: " + BadParameterException.shown(value)
                    + ". The year goes from 1 to 9999." + DATES);
        }
        return date;
    }
}
