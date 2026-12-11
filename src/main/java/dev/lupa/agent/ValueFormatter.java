package dev.lupa.agent;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Map;

/**
 * Turns captured values into short text without running application code.
 * toString() is only called on well-known JDK value types; application objects are
 * printed field by field through reflection, so reading a value cannot trigger side effects.
 * Fields with sensitive names are masked without being read, and text is scrubbed of secrets.
 */
final class ValueFormatter {

    private static final int MAX_TEXT = 200;
    private static final int MAX_VALUE = 500;
    private static final int MAX_FIELDS = 12;
    private static final int MAX_ELEMENTS = 5;

    private ValueFormatter() {
    }

    static String format(Object value) {
        String text = format(value, 1);
        return text.length() <= MAX_VALUE ? text : text.substring(0, MAX_VALUE) + "...";
    }

    /**
     * True for the JDK's own collections and maps, whose size and iteration are known to have no side
     * effects. Anything else, such as a lazily loaded collection of a persistence library or a wrapper
     * around an unknown collection, is never touched: reading it could run a database query.
     */
    static boolean knownContainer(Object value) {
        String name = value.getClass().getName();
        if (value.getClass().getClassLoader() != null || !(value instanceof Collection || value instanceof Map)) {
            return false;
        }
        return KNOWN_CONTAINERS.contains(name) || name.startsWith("java.util.ImmutableCollections$")
                || name.startsWith("java.util.Collections$Empty") || name.startsWith("java.util.Collections$Singleton");
    }

    private static final java.util.Set<String> KNOWN_CONTAINERS = java.util.Set.of(
            "java.util.ArrayList", "java.util.LinkedList", "java.util.ArrayDeque", "java.util.Vector", "java.util.Stack",
            "java.util.Arrays$ArrayList", "java.util.HashSet", "java.util.LinkedHashSet", "java.util.TreeSet",
            "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap", "java.util.EnumMap",
            "java.util.RegularEnumSet", "java.util.JumboEnumSet", "java.util.PriorityQueue",
            "java.util.concurrent.ConcurrentHashMap", "java.util.concurrent.CopyOnWriteArrayList",
            "java.util.concurrent.ConcurrentLinkedQueue", "java.util.concurrent.ConcurrentLinkedDeque");

    private static String format(Object value, int depth) {
        if (value == null) {
            return "null";
        }
        if (value instanceof ValuePath.Missing) {
            return value.toString();
        }
        if (value instanceof CharSequence) {
            if (value.getClass().getClassLoader() != null) {
                return value.getClass().getSimpleName() + "(not read)"; // an application's own text type: toString is its code
            }
            return '"' + clip(Masking.scrub(value.toString())) + '"';
        }
        if (value instanceof Enum) {
            return ((Enum<?>) value).name();
        }
        if (isSimple(value)) {
            return value.toString();
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            return formatArray(value, depth);
        }
        if (value instanceof Collection || value instanceof Map) {
            return knownContainer(value) ? formatContainer(value, depth) : type.getSimpleName() + "(not read)";
        }
        if (depth <= 0) {
            return type.getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(value));
        }
        return formatFields(value, depth);
    }

    /** Size and the first few elements. Elements keep the depth of the container, so a list of orders shows their fields. */
    private static String formatContainer(Object container, int depth) {
        StringBuilder text = new StringBuilder(container.getClass().getSimpleName());
        try {
            boolean map = container instanceof Map;
            int size = map ? ((Map<?, ?>) container).size() : ((Collection<?>) container).size();
            text.append("(size=").append(size).append(')');
            if (size == 0) {
                return text.toString();
            }
            text.append(map ? '{' : '[');
            int shown = 0;
            for (Object element : map ? ((Map<?, ?>) container).entrySet() : (Collection<?>) container) {
                if (shown == MAX_ELEMENTS) {
                    text.append(", ...");
                    break;
                }
                if (shown++ > 0) {
                    text.append(", ");
                }
                if (map) {
                    Map.Entry<?, ?> entry = (Map.Entry<?, ?>) element;
                    boolean named = entry.getKey() instanceof String;
                    text.append(named ? clip((String) entry.getKey()) : format(entry.getKey(), 0)).append('=')
                            .append(named && Masking.hidden((String) entry.getKey()) ? Masking.MASK : format(entry.getValue(), depth));
                } else {
                    text.append(format(element, depth));
                }
            }
            return text.append(map ? '}' : ']').toString();
        } catch (RuntimeException changing) {
            return text.append("<changed while it was read>").toString(); // another thread modified it
        }
    }

    private static boolean isSimple(Object value) {
        if (value instanceof Boolean || value instanceof Character) {
            return true;
        }
        if (value instanceof Number) {
            return value.getClass().getClassLoader() == null; // an application's own number type could run its code
        }
        if (value instanceof Enum) {
            return false; // handled by the caller: name() is final, toString() may be overridden
        }
        String name = value.getClass().getName();
        return name.startsWith("java.time.") || name.equals("java.util.UUID") || name.equals("java.util.Date")
                || name.equals("java.util.Currency") || name.equals("java.util.Locale");
    }

    private static String formatArray(Object array, int depth) {
        int length = Array.getLength(array);
        StringBuilder text = new StringBuilder(array.getClass().getComponentType().getSimpleName())
                .append('[').append(length).append(']');
        if (array instanceof byte[] || array instanceof char[]) {
            // Raw bytes and characters are how keys and passwords are held; their length says enough.
            return text.toString();
        }
        text.append('{');
        for (int i = 0; i < Math.min(length, MAX_ELEMENTS); i++) {
            if (i > 0) {
                text.append(", ");
            }
            text.append(format(Array.get(array, i), depth - 1));
        }
        if (length > MAX_ELEMENTS) {
            text.append(", ...");
        }
        return text.append('}').toString();
    }

    private static String formatFields(Object value, int depth) {
        StringBuilder text = new StringBuilder(value.getClass().getSimpleName()).append('{');
        int count = 0;
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                if (count == MAX_FIELDS) {
                    return text.append(", ...}").toString();
                }
                if (count++ > 0) {
                    text.append(", ");
                }
                text.append(field.getName()).append('=').append(Masking.hidden(field.getName())
                        ? Masking.MASK : format(read(field, value), depth - 1));
            }
        }
        return text.append('}').toString();
    }

    /** Reads a field, or returns a marker when the module system does not allow access. */
    static Object read(Field field, Object owner) {
        try {
            field.setAccessible(true);
            return field.get(owner);
        } catch (RuntimeException | IllegalAccessException denied) {
            return Unreadable.INSTANCE;
        }
    }

    private static String clip(String text) {
        return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT) + "...";
    }

    /** Placeholder for a value that could not be read. */
    enum Unreadable {
        INSTANCE;

        @Override
        public String toString() {
            return "<unreadable>";
        }
    }
}
