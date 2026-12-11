package dev.lupa.build;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * Build step: moves the bundled ASM library from {@code org.objectweb.asm} to a private package.
 * The agent shares a class path with the application it is loaded into. Without this step an
 * application that brings its own ASM would get the agent's copy instead of its own.
 *
 * <pre>
 * java -cp asm.jar:asm-commons.jar:build-tools dev.lupa.build.Relocate &lt;classes directory&gt;
 * </pre>
 */
public final class Relocate {

    private static final String FROM = "org/objectweb/asm/";
    private static final String TO = "dev/lupa/shaded/asm/";

    private Relocate() {
    }

    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[0]);
        List<Path> classes = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            files.filter(file -> file.toString().endsWith(".class")).forEach(classes::add);
        }
        Remapper remapper = new Remapper() {
            @Override
            public String map(String internalName) {
                return internalName.startsWith(FROM) ? TO + internalName.substring(FROM.length()) : internalName;
            }
        };
        int moved = 0;
        for (Path file : classes) {
            ClassReader reader = new ClassReader(Files.readAllBytes(file));
            ClassWriter writer = new ClassWriter(0);
            reader.accept(new ClassRemapper(writer, remapper), 0);
            String relative = root.relativize(file).toString().replace('\\', '/');
            Path target = relative.startsWith(FROM) ? root.resolve(TO + relative.substring(FROM.length())) : file;
            Files.createDirectories(target.getParent());
            Files.write(target, writer.toByteArray());
            if (!target.equals(file)) {
                Files.delete(file);
                moved++;
            }
        }
        Path old = root.resolve("org/objectweb");
        if (Files.exists(old)) {
            try (Stream<Path> leftovers = Files.walk(old)) {
                for (Path path : leftovers.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
            Path org = root.resolve("org");
            try (Stream<Path> remaining = Files.list(org)) {
                if (remaining.findAny().isEmpty()) {
                    Files.delete(org);
                }
            }
        }
        System.out.println("moved " + moved + " ASM classes to a private package, rewrote " + classes.size() + " classes");
    }
}
