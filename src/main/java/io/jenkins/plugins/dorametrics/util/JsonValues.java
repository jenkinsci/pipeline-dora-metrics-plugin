package io.jenkins.plugins.dorametrics.util;

import net.sf.json.JSONNull;

/** Values for json-lib objects. */
public final class JsonValues {

    private JsonValues() {}

    /** A JSON null for a missing value; putting a Java null would drop the key instead. */
    public static Object orNull(Object value) {
        return value == null ? JSONNull.getInstance() : value;
    }
}
