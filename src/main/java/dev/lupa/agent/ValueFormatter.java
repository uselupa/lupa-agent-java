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

    // A watch the person set on purpose is read in full: more fields, more elements, deeper objects.
    // Requests and errors that happen all the time keep the small limits above.
    private static final int FULL_TEXT = 2000;
    private static final int FULL_VALUE = 30000;
    private static final int FULL_FIELDS = 300;
    private static final int FULL_ELEMENTS = 100;
    private static final int FULL_DEPTH = 3;
    private static final ThreadLocal<Boolean> FULL = new ThreadLocal<>();

    private static boolean full() {
        return Boolean.TRUE.equals(FULL.get());
    }

    private static int maxText() {
        return full() ? FULL_TEXT : MAX_TEXT;
    }

    private static int maxFields() {
        return full() ? FULL_FIELDS : MAX_FIELDS;
    }

    private static int maxElements() {
        return full() ? FULL_ELEMENTS : MAX_ELEMENTS;
    }

    /** The value with everything a watch is meant to show, within bounds that keep one hit small enough to send. */
    static String formatFull(Object value) {
        FULL.set(Boolean.TRUE);
        try {
            String text = format(value, FULL_DEPTH);
            return text.length() <= FULL_VALUE ? text : text.substring(0, FULL_VALUE) + "...";
        } finally {
            FULL.remove();
        }
    }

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
        if (value instanceof Unreadable) {
            return value.toString();
        }
        if (value instanceof java.util.Optional) { // a final class of the JDK: asking it runs nothing of the application
            return "Optional{value=" + format(((java.util.Optional<?>) value).orElse(null), depth) + "}";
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

    /** What a person calls the container: List.of(a, b) is a List, not the "List12" the JDK keeps it in. */
    private static String containerName(Object container) {
        String name = container.getClass().getName();
        if (name.startsWith("java.util.ImmutableCollections$") || name.startsWith("java.util.Collections$")) {
            return container instanceof Map ? "Map" : container instanceof java.util.Set ? "Set" : container instanceof java.util.List ? "List" : "Collection";
        }
        return container.getClass().getSimpleName();
    }

    /** Size and the first few elements. Elements keep the depth of the container, so a list of orders shows their fields. */
    private static String formatContainer(Object container, int depth) {
        StringBuilder text = new StringBuilder(containerName(container));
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
                if (shown == maxElements()) {
                    text.append(", ... +").append(size - shown).append(" more");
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
        for (int i = 0; i < Math.min(length, maxElements()); i++) {
            if (i > 0) {
                text.append(", ");
            }
            text.append(format(Array.get(array, i), depth - 1));
        }
        if (length > maxElements()) {
            text.append(", ... +").append(length - maxElements()).append(" more");
        }
        return text.append('}').toString();
    }

    /**
     * The name a captured variable has in the source it was written in, for the synthetic field a
     * compiler such as javac keeps it in: {@code val$v} holds the variable {@code v} captured by an
     * anonymous or local class from the method around it. Null for every other field name.
     */
    static String capturedName(String fieldName) {
        if (fieldName.startsWith("val$") && fieldName.length() > 4 && Character.isJavaIdentifierStart(fieldName.charAt(4))) {
            return fieldName.substring(4);
        }
        return null;
    }

    /** How many instance fields the object has in all, so a cut-off list can say how much it left out. */
    private static int fieldCount(Object value) {
        int total = 0;
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (shown(field)) {
                    total++;
                }
            }
        }
        return total;
    }

    /** Instance fields worth showing: ordinary fields, and synthetic fields holding a captured variable. */
    private static boolean shown(Field field) {
        return !Modifier.isStatic(field.getModifiers())
                && (!field.isSynthetic() || capturedName(field.getName()) != null);
    }

    private static String formatFields(Object value, int depth) {
        StringBuilder text = new StringBuilder(value.getClass().getSimpleName()).append('{');
        int count = 0;
        boolean closed = value.getClass().getClassLoader() == null; // the JDK keeps the fields of most of its classes to itself
        for (Class<?> type = value.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!shown(field)) {
                    continue;
                }
                Object inside = read(field, value);
                if (closed && inside == Unreadable.INSTANCE) {
                    return value.getClass().getSimpleName() + "(unreadable)";
                }
                closed = false;
                if (count == maxFields()) {
                    return text.append(", ... +").append(fieldCount(value) - maxFields()).append(" more}").toString();
                }
                if (count++ > 0) {
                    text.append(", ");
                }
                String captured = capturedName(field.getName());
                String name = field.isSynthetic() && captured != null ? captured : field.getName();
                text.append(name).append('=').append(Masking.hidden(name)
                        ? Masking.MASK : format(inside, depth - 1));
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
        int limit = maxText();
        return text.length() <= limit ? text : text.substring(0, limit) + "...";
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
