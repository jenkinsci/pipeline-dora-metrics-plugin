package io.jenkins.plugins.dorametrics.util;

import java.math.BigInteger;
import java.util.Locale;

/**
 * Shared duration formatting utility. Single source of truth for
 * converting milliseconds to human-readable strings.
 */
public final class DurationFormatter {

    private DurationFormatter() {}

    public static String format(long ms) {
        if (ms < 60_000) {
            return (ms / 1000) + "s";
        } else if (ms < 3600_000) {
            long min = ms / 60_000;
            long sec = (ms % 60_000) / 1000;
            return min + "m " + sec + "s";
        } else if (ms < 86400_000) {
            return String.format(Locale.ROOT, "%.1fh", ms / 3600_000.0);
        } else {
            return String.format(Locale.ROOT, "%.1fd", ms / 86400_000.0);
        }
    }

    /** Days of a period, from 1. More than 3650 is read as 3650, anything else is refused. */
    public static int parseDays(String param, int defaultVal) {
        return wholeNumber("days", "days", param, defaultVal, 3650);
    }

    public static int parseLimit(String param, int defaultVal) {
        return parseLimit(param, defaultVal, 100);
    }

    /** Rows per ranking, from 1. More than {@code max} is read as {@code max}, anything else is refused. */
    public static int parseLimit(String param, int defaultVal, int max) {
        return wholeNumber("limit", "rows", param, defaultVal, max);
    }

    private static int wholeNumber(String name, String unit, String param, int defaultVal, int max) {
        if (param == null || param.isEmpty()) return defaultVal;
        try {
            // the digits Integer.parseInt reads, at any length, since a number too long for an int is only too large
            BigInteger value = new BigInteger(param);
            if (value.signum() > 0) {
                return value.min(BigInteger.valueOf(max)).intValue();
            }
        } catch (NumberFormatException e) {
            // refused below
        }
        throw new BadParameterException(name, name + " is " + BadParameterException.shown(param)
                + ". Give a whole number of " + unit + ", 1 or more.");
    }
}
