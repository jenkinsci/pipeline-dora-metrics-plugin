package io.jenkins.plugins.dorametrics.store;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * The recorded jobs a read covers. Either every job but some, which is how administrators and
 * the scheduled export read, or only the named ones, which is how everyone else reads. With a
 * list of names, a name the list does not hold is left out, so a job recorded, renamed or
 * deleted after the list was made shows less, never more, in a single read. A read in pages
 * matches each page against the names on its own, so a job renamed to one of them between two
 * pages is matched too, and its sink asks again through {@link MetricsStore.BuildSink#jobsTaken}.
 */
public final class JobScope {

    private final List<String> names;
    /** True when the read covers only {@link #names}, false when it covers every job but those. */
    private final boolean only;

    private JobScope(List<String> names, boolean only) {
        this.names = names;
        this.only = only;
    }

    /** Every job but the given ones. */
    public static JobScope excluding(Set<String> excludedJobs) {
        return new JobScope(usable(excludedJobs), false);
    }

    /** Only the given jobs. An empty set covers no job at all. */
    public static JobScope only(Set<String> jobs) {
        return new JobScope(usable(jobs), true);
    }

    /**
     * The SQL condition on the job name column, with one bind variable per name so the names
     * are never interpolated. The bundled SQLite accepts 250000 bind variables per statement.
     * The unary plus on the allow list keeps SQLite on the timestamp index, as with the result
     * conditions, however long the list.
     */
    String condition(String column) {
        if (only) {
            return names.isEmpty() ? " AND 0"
                    : " AND +" + column + " IN (" + placeholders(names.size()) + ")";
        }
        return names.isEmpty() ? "" : " AND " + column + " NOT IN (" + placeholders(names.size()) + ")";
    }

    /** Binds the names starting at index and returns the next free index. */
    int bind(PreparedStatement ps, int index) throws SQLException {
        for (String name : names) {
            ps.setString(index++, name);
        }
        return index;
    }

    private static String placeholders(int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            sb.append('?');
        }
        return sb.toString();
    }

    /**
     * The names that can be matched against {@code job_name}, in a fixed order so the
     * placeholders and the bound values always line up. A null entry is dropped rather than
     * bound: {@code job_name NOT IN (NULL)} is NULL for every row in SQL, which would reduce
     * every metric to zero instead of leaving out one job. No recorded job name is null or
     * empty, but the store's overloads are public API and a caller-supplied set can hold one.
     */
    private static List<String> usable(Set<String> names) {
        if (names == null || names.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> usable = new ArrayList<>(names.size());
        for (String name : names) {
            if (name != null && !name.isEmpty()) {
                usable.add(name);
            }
        }
        return Collections.unmodifiableList(usable);
    }
}
