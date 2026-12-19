package dev.lupa.agent;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A read-only path to a value: a variable, then fields, list or array positions, and a few calls
 * that are known to be free of side effects. Examples: {@code total}, {@code order.customer.id},
 * {@code items[0].price}, {@code items.size()}, {@code status.name()}.
 *
 * <p>Only {@code size()}, {@code isEmpty()}, {@code length()}, {@code name()} and {@code ordinal()}
 * can be called, and only on JDK types whose implementation is known. Nothing written by the
 * application is ever run.
 */
final class ValuePath {

    private static final Pattern STEP = Pattern.compile("([A-Za-z_$][\\w$]*)(\\(\\))?((?:\\[\\d{1,9}\\])*)");
    private static final Pattern INDEX = Pattern.compile("\\[(\\d+)\\]");
    private static final Set<String> CALLS = Set.of("size", "isEmpty", "length", "name", "ordinal");

    final String text;
    private final List<Step> steps;

    private ValuePath(String text, List<Step> steps) {
        this.text = text;
        this.steps = steps;
    }

    /** Throws {@link IllegalArgumentException} with a message for the user if the text is not a valid path. */
    static ValuePath parse(String raw) {
        String text = raw.trim();
        List<Step> steps = new ArrayList<>();
        for (String part : text.split("\\.", -1)) {
            Matcher matcher = STEP.matcher(part);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("'" + text + "' is not a readable path such as order.total, items[0].price or items.size()");
            }
            boolean call = matcher.group(2) != null;
            if (call && (steps.isEmpty() || !CALLS.contains(matcher.group(1)))) {
                throw new IllegalArgumentException("'" + text + "': only size(), isEmpty(), length(), name() and ordinal() can be called, on a value");
            }
            List<Integer> indexes = new ArrayList<>();
            Matcher index = INDEX.matcher(matcher.group(3));
            while (index.find()) {
                indexes.add(Integer.parseInt(index.group(1)));
            }
            steps.add(new Step(matcher.group(1), call, indexes));
        }
        return new ValuePath(text, steps);
    }

    /** True if any name on the path must not be shown. Calls are not names. */
    boolean hidden() {
        for (Step step : steps) {
            if (!step.call && Masking.hidden(step.name)) {
                return true;
            }
        }
        return false;
    }

    /** The value at the end of the path, or a {@link Missing} that says why it could not be read. */
    Object read(String[] names, Object[] values) {
        Step first = steps.get(0);
        Object current = null;
        boolean found = false;
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(first.name)) {
                current = values[i];
                found = true;
                break;
            }
        }
        if (!found) {
            return new Missing("<no variable '" + first.name + "' on this line>");
        }
        current = at(current, first.indexes);
        for (int i = 1; i < steps.size() && !(current instanceof Missing); i++) {
            Step step = steps.get(i);
            if (current == null) {
                return null;
            }
            current = step.call ? call(current, step.name) : field(current, step.name);
            current = at(current, step.indexes);
        }
        return current;
    }

    private static Object field(Object owner, String name) {
        if (owner.getClass().isArray() && "length".equals(name)) {
            return Array.getLength(owner);
        }
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                return ValueFormatter.read(field, owner);
            } catch (NoSuchFieldException notHere) {
                // keep looking in the superclass
            }
        }
        // A variable an anonymous or local class captured is kept in a synthetic val$name field;
        // in the source it is read by its own name, so a path may use that name too.
        if (ValueFormatter.capturedName(name) == null) {
            for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    Field field = type.getDeclaredField("val$" + name);
                    if (field.isSynthetic()) {
                        return ValueFormatter.read(field, owner);
                    }
                } catch (NoSuchFieldException notHere) {
                    // keep looking in the superclass
                }
            }
        }
        return new Missing("<no field '" + name + "' in " + owner.getClass().getSimpleName() + ">");
    }

    private static Object call(Object target, String name) {
        try {
            if (target instanceof CharSequence && target.getClass().getClassLoader() == null && "length".equals(name)) {
                return ((CharSequence) target).length();
            }
            if (target instanceof CharSequence && target.getClass().getClassLoader() == null && "isEmpty".equals(name)) {
                return ((CharSequence) target).length() == 0;
            }
            if (target instanceof Enum && "name".equals(name)) {
                return ((Enum<?>) target).name();
            }
            if (target instanceof Enum && "ordinal".equals(name)) {
                return ((Enum<?>) target).ordinal();
            }
            if (target.getClass().isArray() && ("size".equals(name) || "length".equals(name))) {
                return Array.getLength(target);
            }
            if (ValueFormatter.knownContainer(target)) {
                int size = target instanceof Map ? ((Map<?, ?>) target).size() : ((Collection<?>) target).size();
                if ("size".equals(name)) {
                    return size;
                }
                if ("isEmpty".equals(name)) {
                    return size == 0;
                }
            }
        } catch (RuntimeException changing) {
            return new Missing("<changed while it was read>");
        }
        return new Missing("<cannot call " + name + "() on " + target.getClass().getSimpleName() + ">");
    }

    private static Object at(Object start, List<Integer> indexes) {
        Object current = start;
        for (int index : indexes) {
            if (current == null || current instanceof Missing) {
                return current;
            }
            try {
                if (current.getClass().isArray()) {
                    current = index < Array.getLength(current) ? Array.get(current, index) : new Missing("<no element " + index + ">");
                } else if (current instanceof List && ValueFormatter.knownContainer(current)) {
                    List<?> list = (List<?>) current;
                    current = index < list.size() ? list.get(index) : new Missing("<no element " + index + ">");
                } else {
                    current = new Missing("<cannot take [" + index + "] of " + current.getClass().getSimpleName() + ">");
                }
            } catch (RuntimeException changing) {
                current = new Missing("<changed while it was read>");
            }
        }
        return current;
    }

    private static final class Step {
        final String name;
        final boolean call;
        final List<Integer> indexes;

        Step(String name, boolean call, List<Integer> indexes) {
            this.name = name;
            this.call = call;
            this.indexes = indexes;
        }
    }

    /** Stands in for a value that could not be read; its text explains why. */
    static final class Missing {
        final String text;

        Missing(String text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
