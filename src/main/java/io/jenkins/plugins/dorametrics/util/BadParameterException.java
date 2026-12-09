package io.jenkins.plugins.dorametrics.util;

/**
 * A request parameter that cannot be used as given. The message says why and what to send,
 * and {@link #parameter} names it, so a client can react without reading the text.
 */
public final class BadParameterException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;
    /** Longest part of a value repeated in a message, in characters. */
    private static final int SHOWN = 40;

    public final String parameter;

    public BadParameterException(String parameter, String message) {
        super(message);
        this.parameter = parameter;
    }

    /**
     * A value as it may appear in a message: letters, digits and {@code + - . : / _} as they are,
     * anything else as a {@code \}{@code uXXXX} escape, cut after {@value #SHOWN} characters.
     * So a message can carry neither markup nor a line break, and a space that made a value
     * unusable can be seen.
     */
    public static String shown(String value) {
        StringBuilder out = new StringBuilder();
        int end = Math.min(value.length(), SHOWN);
        for (int i = 0; i < end; i++) {
            char c = value.charAt(i);
            if (c < 128 && (Character.isLetterOrDigit(c) || "+-.:/_".indexOf(c) >= 0)) {
                out.append(c);
            } else {
                out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            }
        }
        return end < value.length() ? out.append("...").toString() : out.toString();
    }
}
