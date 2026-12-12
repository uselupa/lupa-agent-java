package dev.lupa.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Only when": a probe with a condition reports a hit only if every comparison holds.
 * A comparison is a {@link ValuePath}, an operator and a constant, and comparisons are joined
 * with {@code &&}. Examples: {@code discount > 50}, {@code order.status == "PAID" && items.size() >= 3},
 * {@code customer != null}. Like everything else it only reads.
 */
final class Condition {

    private static final Pattern COMPARISON = Pattern.compile(
            "\\s*(\\S+?)\\s*(==|!=|>=|<=|>|<)\\s*(-?\\d+(?:\\.\\d+)?|\"[^\"]*\"|true|false|null)\\s*");
    private static final int MAX_LENGTH = 200;

    final String text;
    private final List<Comparison> comparisons;

    private Condition(String text, List<Comparison> comparisons) {
        this.text = text;
        this.comparisons = comparisons;
    }

    /** Throws {@link IllegalArgumentException} with a message for the user if the text is not a valid condition. */
    static Condition parse(String raw) {
        String text = raw.trim();
        if (text.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("the condition is longer than " + MAX_LENGTH + " characters");
        }
        List<Comparison> comparisons = new ArrayList<>();
        for (String part : text.split("&&", -1)) {
            Matcher matcher = COMPARISON.matcher(part);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("'" + part.trim() + "' is not a comparison such as discount > 50, "
                        + "status == \"PAID\" or customer != null");
            }
            ValuePath path = ValuePath.parse(matcher.group(1));
            if (path.hidden()) {
                throw new IllegalArgumentException("a condition cannot use '" + path.text + "': its value is masked");
            }
            String operator = matcher.group(2);
            String constant = matcher.group(3);
            boolean ordered = !"==".equals(operator) && !"!=".equals(operator);
            Object expected;
            if ("null".equals(constant)) {
                expected = null;
            } else if ("true".equals(constant) || "false".equals(constant)) {
                expected = Boolean.valueOf(constant);
            } else if (constant.startsWith("\"")) {
                expected = constant.substring(1, constant.length() - 1);
            } else {
                expected = new BigDecimal(constant);
            }
            if (ordered && !(expected instanceof BigDecimal)) {
                throw new IllegalArgumentException("'" + operator + "' compares numbers; use == or != with " + constant);
            }
            comparisons.add(new Comparison(path, operator, expected));
        }
        return new Condition(text, comparisons);
    }

    /** False if any comparison does not hold or its value cannot be read. */
    boolean holds(String[] names, Object[] values) {
        for (Comparison comparison : comparisons) {
            if (!comparison.holds(comparison.path.read(names, values))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Why this condition cannot match on this line, or null if every value it needs can be read. Said once
     * to the person, so that a watch that never captures anything explains itself.
     */
    String unreadable(String[] names, Object[] values) {
        for (Comparison comparison : comparisons) {
            Object actual = comparison.path.read(names, values);
            if (actual instanceof ValuePath.Missing) {
                StringBuilder known = new StringBuilder();
                for (String name : names) {
                    if (!Masking.hidden(name) && !name.startsWith("$") && !name.equals("this")) {
                        known.append(known.length() == 0 ? "" : ", ").append(name);
                    }
                }
                return "The condition '" + text + "' cannot match: " + ((ValuePath.Missing) actual).text.replaceAll("^<|>$", "")
                        + (known.length() == 0 ? "" : ". Variables here: " + known);
            }
        }
        return null;
    }

    /**
     * What the condition looked at on this run: the text of each value it compares and the value it
     * had, in the order of the condition, without repeats. A value that cannot be read is left out.
     */
    List<String[]> seen(String[] names, Object[] values) {
        List<String[]> result = new ArrayList<>();
        for (Comparison comparison : comparisons) {
            String text = comparison.path.text;
            Object actual = comparison.path.read(names, values);
            if (actual instanceof ValuePath.Missing || comparison.path.hidden()) {
                continue;
            }
            boolean repeated = false;
            for (String[] known : result) {
                repeated |= known[0].equals(text);
            }
            if (!repeated) {
                result.add(new String[] {text, ValueFormatter.formatFull(actual)});
            }
        }
        return result;
    }

    private static final class Comparison {
        final ValuePath path;
        final String operator;
        final Object expected;

        Comparison(ValuePath path, String operator, Object expected) {
            this.path = path;
            this.operator = operator;
            this.expected = expected;
        }

        boolean holds(Object actual) {
            if (actual instanceof ValuePath.Missing) {
                return false;
            }
            boolean negate = "!=".equals(operator);
            if (expected == null || actual == null) {
                return ("==".equals(operator) || negate) && ((actual == expected) != negate);
            }
            if (expected instanceof BigDecimal) {
                BigDecimal number = number(actual);
                if (number == null) {
                    return false;
                }
                int order = number.compareTo((BigDecimal) expected);
                switch (operator) {
                    case "==": return order == 0;
                    case "!=": return order != 0;
                    case ">": return order > 0;
                    case ">=": return order >= 0;
                    case "<": return order < 0;
                    default: return order <= 0;
                }
            }
            if (expected instanceof Boolean) {
                return actual instanceof Boolean && (actual.equals(expected) != negate);
            }
            String text = actual instanceof Enum ? ((Enum<?>) actual).name()
                    : actual instanceof CharSequence && actual.getClass().getClassLoader() == null ? actual.toString() : null;
            return text != null && (text.equals(expected) != negate);
        }

        private static BigDecimal number(Object value) {
            try {
                if (value instanceof Double || value instanceof Float) {
                    double d = ((Number) value).doubleValue();
                    return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
                }
                if (value instanceof Number && value.getClass().getClassLoader() == null) {
                    return new BigDecimal(value.toString());
                }
                if (value instanceof Character) {
                    return BigDecimal.valueOf((Character) value);
                }
            } catch (NumberFormatException notPlain) {
                return null;
            }
            return null;
        }
    }
}
