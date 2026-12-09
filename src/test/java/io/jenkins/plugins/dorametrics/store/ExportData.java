package io.jenkins.plugins.dorametrics.store;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Builds and stages with the text an export has to escape or keep as it is, start times shared
 * by several builds, and builds recorded out of order, for comparing exports byte for byte.
 */
public final class ExportData {

    private ExportData() {}

    public static final List<String> TEXT = List.of("app", "team/svc", "a,b", "q\"uote", "=cmd", "+x", "-y", "@z",
            "\ttab", "semi;colon", "line\nbreak", "cr\rx", "é😀/main", "＝wide", "null", "{\"a\":1}", "[1,2]",
            "function(){}", "back\\slash", "</script>", " sep", "ctrl\u0001x", " spaced ", "true", "12");
    private static final List<String> RESULTS = List.of("SUCCESS", "SUCCESS", "FAILURE", "UNSTABLE", "ABORTED",
            "NOT_BUILT", "null", "=1+1");
    private static final List<String> OPTIONAL = List.of("", "main", "feature/x", "null", "\"q\"", "😀", "SCM", "a,b");

    private static String text(Random r) {
        return TEXT.get(r.nextInt(TEXT.size()));
    }

    private static String optional(Random r) {
        return r.nextInt(4) == 0 ? null : r.nextBoolean() ? OPTIONAL.get(r.nextInt(OPTIONAL.size())) : text(r);
    }

    /**
     * Records {@code count} builds that start between {@code fromMs} and {@code toMs}, many on the
     * same millisecond, in random order, each with up to three stages.
     */
    public static void seed(MetricsStore store, Random r, int count, long fromMs, long toMs) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            order.add(i);
        }
        Collections.shuffle(order, r);
        long span = Math.max(1, (toMs - fromMs) / Math.max(1, count / 3));
        for (int i : order) {
            long at = fromMs + (i / 3) * span;
            long id = store.insertBuild(text(r), i + 1, at, r.nextInt(3) == 0 ? 0 : r.nextInt(3_600_000),
                    RESULTS.get(r.nextInt(RESULTS.size())), optional(r), optional(r));
            for (int s = r.nextInt(4); s > 0; s--) {
                store.insertStage(id, text(r), r.nextInt(600_000), RESULTS.get(r.nextInt(RESULTS.size())));
            }
        }
    }
}
