package io.jenkins.plugins.dorametrics.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Production Stage Pattern as it is tested on a stage name, or on the job name of a build without
 * stages. A stage name is build data that any Jenkinsfile author chooses, so the test never runs
 * for long. A name longer than {@link #MAX_NAME_LENGTH} is not tested, and the test of one name
 * stops once the pattern has read {@link #NAME_READS} characters of it. The count is of reads,
 * not of time, so a name gets the same answer however busy the machine is. A name the test gives
 * up on, as also one the pattern overflows the stack on, counts as no match, and the first one
 * logs a warning for the pattern. A pattern that is not a valid regex matches nothing, with a
 * warning, though the settings never keep one.
 */
public final class GuardedPattern {

    /** The longest name tested, in characters as SQLite counts them. A longer one never counts as a deployment. */
    static final int MAX_NAME_LENGTH = 256;
    /** The most bytes a name of {@link #MAX_NAME_LENGTH} characters takes in UTF-8, which SQL checks first. */
    static final int MAX_NAME_BYTES = 4 * MAX_NAME_LENGTH;
    /** How many characters the pattern may read from one name before the test gives up on it. */
    static final long NAME_READS = 1_000_000;
    /** The largest count a repetition such as {@code {3}} or {@code {1,3}} may have. */
    public static final int MAX_REPETITION = 256;
    /** The most ways a run of parts may have to match without reading a character. */
    static final long MAX_EMPTY_WAYS = 64;

    private static final Logger LOGGER = Logger.getLogger(MetricsStore.class.getName());
    /** The patterns a warning was logged for, so each logs one. */
    private static final Set<String> WARNED = Collections.newSetFromMap(Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 64;
                }
            }));

    /** What the test of one name gave. */
    enum Answer {
        MATCH,
        NO_MATCH,
        /** The pattern read more than {@link #NAME_READS} characters, or overflowed the stack: no match, and always the same. */
        GAVE_UP,
        /** The caller allowed fewer reads than the name needed and fewer than {@link #NAME_READS}: not tested. */
        NOT_TESTED
    }

    final String regex;
    private final Pattern pattern;

    GuardedPattern(String regex) {
        this.regex = regex;
        Pattern compiled = null;
        try {
            compiled = Pattern.compile(regex);
        } catch (PatternSyntaxException e) {
            warn("is not a valid regular expression");
        }
        this.pattern = compiled;
    }

    /** Tests {@code name}, reading at most {@link #NAME_READS} characters. The answer is the same each time. */
    Answer test(String name) {
        return test(name, NAME_READS, null);
    }

    /**
     * As above, reading no more than {@code allowed} characters either, and adding the characters
     * read to {@code spent} when it is given. Only {@link Answer#NOT_TESTED} depends on {@code allowed}.
     */
    Answer test(String name, long allowed, long[] spent) {
        if (pattern == null || name == null || tooLong(name)) {
            return Answer.NO_MATCH;
        }
        long reads = Math.min(NAME_READS, allowed);
        if (reads <= 0) {
            return Answer.NOT_TESTED;
        }
        Counted counted = new Counted(name, reads);
        try {
            boolean match = pattern.matcher(counted).matches();
            return match ? Answer.MATCH : Answer.NO_MATCH;
        } catch (OutOfReads e) {
            if (reads < NAME_READS) {
                return Answer.NOT_TESTED;
            }
            warn("read more than " + NAME_READS + " characters of a name");
            return Answer.GAVE_UP;
        } catch (StackOverflowError e) {
            warn("overflowed the stack on a name");
            return Answer.GAVE_UP;
        } finally {
            if (spent != null) {
                spent[0] += reads - Math.max(0, counted.left);
            }
        }
    }

    /** Whether {@code name} is a whole match. */
    boolean matches(String name) {
        return test(name) == Answer.MATCH;
    }

    /** Whether {@code name} is longer than {@link #MAX_NAME_LENGTH} characters, as SQL length counts them. */
    static boolean tooLong(String name) {
        return name.length() > MAX_NAME_LENGTH && (name.length() > 2 * MAX_NAME_LENGTH
                || name.codePointCount(0, name.length()) > MAX_NAME_LENGTH);
    }

    /**
     * Why Production Stage Pattern {@code regex} is refused for how it can match without reading,
     * or null when it is not. A part that can match without reading a character, such as
     * {@code (?:^){1000}} or {@code (?:|)}, runs without a read, so the count of reads cannot stop
     * it. Such a part may not be repeated two times or more, and no count may be above
     * {@link #MAX_REPETITION}. Parts next to each other that can each match without reading
     * multiply their ways to do so, as {@code (?:|)(?:|)} has four, and the matcher may try every
     * one of them, so no run of such parts may have more than {@link #MAX_EMPTY_WAYS}. A part has
     * no way when it must read a character, one when it is an anchor, a back reference, a flag
     * group or empty, the sum of its alternatives' ways, the product of its parts' ways, and one
     * more when it may be repeated zero times. The inside of a lookaround is counted as a pattern
     * of its own, and the lookaround has its ways, at least one, so lookarounds inside each other
     * multiply as groups do. Text in a character class, escaped or between {@code \Q}
     * and {@code \E} reads a character. With the x flag anywhere, white space and comments count
     * as empty. The regex is expected to compile. The problem reads as a sentence that starts
     * with the pattern, such as "repeats more than 256 times".
     */
    public static String repetitionProblem(String regex) {
        return new Repeats(regex).problem();
    }

    /** {@code a} times {@code b}, at most one more than {@link #MAX_EMPTY_WAYS}, so a long run cannot wrap. */
    private static long times(long a, long b) {
        return a == 0 || b == 0 ? 0 : Math.min(MAX_EMPTY_WAYS + 1, a * b);
    }

    /** {@code a} plus {@code b}, at most one more than {@link #MAX_EMPTY_WAYS}. */
    private static long plus(long a, long b) {
        return Math.min(MAX_EMPTY_WAYS + 1, a + b);
    }

    /** Reads a regex for {@link #repetitionProblem}. Each part gives its ways to match without reading. */
    private static final class Repeats {
        private final String regex;
        private final int n;
        /** The x flag is set somewhere, so white space and comments may be empty. */
        private final boolean comments;
        private int i;
        private String problem;

        Repeats(String regex) {
            this.regex = regex;
            this.n = regex.length();
            this.comments = regex.matches("(?s).*\\(\\?[a-zA-Z]*x.*");
        }

        String problem() {
            while (i < n && problem == null) {
                alternatives();
                // only a stray ) is left, which a valid regex does not have
                i++;
            }
            return problem;
        }

        /** Reads alternatives up to a ) or the end, and the sum of their ways. */
        private long alternatives() {
            long ways = sequence();
            while (i < n && problem == null && regex.charAt(i) == '|') {
                i++;
                ways = plus(ways, sequence());
            }
            return ways;
        }

        /** Reads parts up to a | or a ), and the product of their ways, refusing a run with too many. */
        private long sequence() {
            long ways = 1;
            long run = 1;
            while (i < n && problem == null) {
                char c = regex.charAt(i);
                if (c == '|' || c == ')') {
                    break;
                }
                long part = repeated("{*+?".indexOf(c) >= 0 ? 1 : part());
                ways = times(ways, part);
                run = part == 0 ? 1 : times(run, part);
                if (run > MAX_EMPTY_WAYS && problem == null) {
                    problem = "has too many ways to match without reading a character";
                }
            }
            return ways;
        }

        /** Reads one part, and its ways to match without reading. */
        private long part() {
            char c = regex.charAt(i);
            if (c == '\\') {
                return escape();
            }
            if (c == '[') {
                i = classEnd(regex, i);
                return 0;
            }
            if (c == '(') {
                return group();
            }
            if (c == '^' || c == '$') {
                i++;
                return 1;
            }
            if (comments && Character.isWhitespace(c)) {
                i++;
                return 1;
            }
            if (comments && c == '#') {
                int end = regex.indexOf('\n', i);
                i = end < 0 ? n : end + 1;
                return 1;
            }
            i += Character.isHighSurrogate(c) && i + 1 < n ? 2 : 1;
            return 0;
        }

        private long escape() {
            if (i + 1 >= n) {
                i = n;
                return 0;
            }
            char c = regex.charAt(i + 1);
            switch (c) {
                case 'Q': {
                    int end = regex.indexOf("\\E", i + 2);
                    boolean none = end == i + 2 || end < 0 && i + 2 == n;
                    i = end < 0 ? n : end + 2;
                    return none ? 1 : 0;
                }
                case 'b':
                    i += 2;
                    // a grapheme boundary; any other brace after it is a repetition
                    if (regex.startsWith("{g}", i)) {
                        i += 3;
                    }
                    return 1;
                case 'B': case 'A': case 'z': case 'Z': case 'G':
                    i += 2;
                    return 1;
                case 'k':
                    i = Math.max(i + 2, regex.indexOf('>', i) + 1);
                    return 1;
                case 'p': case 'P': case 'x': case 'N':
                    i += 2;
                    if (i < n && regex.charAt(i) == '{') {
                        i = braceEnd(i);
                    } else if (c == 'x') {
                        i = Math.min(n, i + 2);
                    } else if (c != 'N') {
                        i = Math.min(n, i + 1);
                    }
                    return 0;
                case 'u':
                    i = Math.min(n, i + 6);
                    return 0;
                case 'c':
                    i = Math.min(n, i + 3);
                    return 0;
                case '0':
                    i += 2;
                    for (int digits = 0; digits < 3 && i < n && regex.charAt(i) >= '0' && regex.charAt(i) <= '7'; digits++) {
                        i++;
                    }
                    return 0;
                default:
                    i += 2;
                    if (c >= '1' && c <= '9') {
                        // a back reference, which can be empty; the digits after it are taken as part of it
                        while (i < n && Character.isDigit(regex.charAt(i))) {
                            i++;
                        }
                        return 1;
                    }
                    return 0;
            }
        }

        private int braceEnd(int open) {
            int close = regex.indexOf('}', open);
            return close < 0 ? n : close + 1;
        }

        private long group() {
            i++;
            boolean around = false;
            if (i < n && regex.charAt(i) == '?') {
                i++;
                char c = i < n ? regex.charAt(i) : ')';
                if (c == ':' || c == '>') {
                    i++;
                } else if (c == '=' || c == '!') {
                    i++;
                    around = true;
                } else if (c == '<' && i + 1 < n && (regex.charAt(i + 1) == '=' || regex.charAt(i + 1) == '!')) {
                    i += 2;
                    around = true;
                } else if (c == '<') {
                    i = Math.max(i + 1, regex.indexOf('>', i) + 1);
                } else {
                    while (i < n && (Character.isLetter(regex.charAt(i)) || regex.charAt(i) == '-')) {
                        i++;
                    }
                    if (i < n && regex.charAt(i) == ')') {
                        i++;
                        return 1;
                    }
                    i++;
                }
            }
            // a lookaround's inside is refused on its own runs, and where it stands it has their ways, at least one
            long ways = alternatives();
            i++;
            return around ? Math.max(1, ways) : ways;
        }

        /**
         * Reads the repetitions after a part with {@code ways}, if any, and the ways of the part
         * with them.
         */
        private long repeated(long ways) {
            while (problem == null) {
                if (comments) {
                    while (i < n && Character.isWhitespace(regex.charAt(i))) {
                        i++;
                    }
                }
                if (i >= n) {
                    return ways;
                }
                char c = regex.charAt(i);
                long least;
                if (c == '*' || c == '?') {
                    i++;
                    least = 0;
                } else if (c == '+') {
                    i++;
                    least = 1;
                } else if (c == '{') {
                    int close = regex.indexOf('}', i);
                    if (close < 0) {
                        i = n;
                        return ways;
                    }
                    least = -1;
                    for (String count : regex.substring(i + 1, close).split(",", -1)) {
                        String digits = count.strip();
                        if (digits.isEmpty()) {
                            continue;
                        }
                        if (digits.length() > 9 || !digits.chars().allMatch(ch -> ch >= '0' && ch <= '9')
                                || Long.parseLong(digits) > MAX_REPETITION) {
                            problem = "repeats more than " + MAX_REPETITION + " times";
                            return ways;
                        }
                        if (least < 0) {
                            least = Long.parseLong(digits);
                        }
                    }
                    least = Math.max(0, least);
                    i = close + 1;
                } else {
                    return ways;
                }
                if (least >= 2 && ways > 0) {
                    problem = "repeats two times or more a part that can match without reading a character";
                    return ways;
                }
                // lazy or possessive
                if (i < n && (regex.charAt(i) == '?' || regex.charAt(i) == '+')) {
                    i++;
                }
                if (least == 0) {
                    ways = plus(ways, 1);
                }
            }
            return ways;
        }
    }

    /** The index after the character class that starts at {@code start}, nested classes included. */
    private static int classEnd(String regex, int start) {
        int depth = 0;
        int i = start;
        while (i < regex.length()) {
            char c = regex.charAt(i);
            if (c == '\\') {
                if (i + 1 < regex.length() && regex.charAt(i + 1) == 'Q') {
                    int end = regex.indexOf("\\E", i + 2);
                    i = end < 0 ? regex.length() : end + 2;
                    continue;
                }
                i += 2;
                continue;
            }
            if (c == '[') {
                depth++;
                // a ] right after [ or [^ is a character in the class
                int next = i + 1;
                if (next < regex.length() && regex.charAt(next) == '^') {
                    next++;
                }
                if (next < regex.length() && regex.charAt(next) == ']') {
                    i = next + 1;
                    continue;
                }
            } else if (c == ']') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
            i++;
        }
        return regex.length();
    }

    private void warn(String what) {
        if (WARNED.add(regex)) {
            LOGGER.warning("Pipeline DORA Metrics: Production Stage Pattern " + regex + " " + what
                    + ", so " + (pattern == null ? "it matches no name." : "that name counts as no match. Other names it gives up on are not logged."));
        }
    }

    /** The name with a count of the characters the matcher may still read, which each read takes one from. */
    private static final class Counted implements CharSequence {
        private final String name;
        private long left;

        Counted(String name, long left) {
            this.name = name;
            this.left = left;
        }

        @Override
        public char charAt(int index) {
            if (--left < 0) {
                throw OutOfReads.INSTANCE;
            }
            return name.charAt(index);
        }

        @Override
        public int length() {
            return name.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return name.subSequence(start, end);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    private static final class OutOfReads extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private static final OutOfReads INSTANCE = new OutOfReads();

        private OutOfReads() {
            super(null, null, false, false);
        }
    }
}
