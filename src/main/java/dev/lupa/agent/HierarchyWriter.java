package dev.lupa.agent;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/**
 * A class writer that recomputes stack map frames without loading any class.
 * The stock implementation resolves common superclasses through {@code Class.forName}, which
 * must not happen inside a class file transformer. This one reads the class files as resources
 * and walks the superclass chain from their headers instead.
 */
final class HierarchyWriter extends ClassWriter {

    private static final String OBJECT = "java/lang/Object";

    private final ClassLoader loader;
    private final Map<String, String[]> headers = new HashMap<>(); // name -> {superName, "I" if interface}

    HierarchyWriter(ClassLoader loader, String currentName, String currentSuper, boolean currentIsInterface) {
        super(ClassWriter.COMPUTE_FRAMES);
        this.loader = loader;
        headers.put(currentName, new String[] {currentSuper, currentIsInterface ? "I" : ""});
    }

    @Override
    protected String getCommonSuperClass(String first, String second) {
        if (first.equals(second)) {
            return first;
        }
        String[] firstHeader = header(first);
        String[] secondHeader = header(second);
        // The verifier treats every interface as Object, and so can we. An unreadable class also
        // falls back to Object: if that is too general, the JVM rejects the class and keeps the original.
        if (firstHeader == null || secondHeader == null || !firstHeader[1].isEmpty() || !secondHeader[1].isEmpty()) {
            return OBJECT;
        }
        List<String> firstChain = chain(first);
        for (String candidate : chain(second)) {
            if (firstChain.contains(candidate)) {
                return candidate;
            }
        }
        return OBJECT;
    }

    private List<String> chain(String name) {
        List<String> chain = new ArrayList<>();
        String current = name;
        while (current != null && chain.size() < 64) {
            chain.add(current);
            String[] header = header(current);
            if (header == null) {
                break;
            }
            current = header[0];
        }
        if (!chain.contains(OBJECT)) {
            chain.add(OBJECT);
        }
        return chain;
    }

    private String[] header(String name) {
        if (headers.containsKey(name)) {
            return headers.get(name);
        }
        String[] header = null;
        String resource = name + ".class";
        try (InputStream in = loader == null
                ? ClassLoader.getSystemResourceAsStream(resource) : loader.getResourceAsStream(resource)) {
            if (in != null) {
                ClassReader reader = new ClassReader(in);
                header = new String[] {
                        reader.getSuperName(), (reader.getAccess() & Opcodes.ACC_INTERFACE) != 0 ? "I" : ""};
            }
        } catch (Exception unreadable) {
            header = null;
        }
        headers.put(name, header);
        return header;
    }
}
