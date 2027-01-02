package dev.scpk.idea;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.jar.JarFile;

/** Read named class files without loading classes or initializing application code. */
public final class LinkageProbe {
    private LinkageProbe() {}

    // Ask the JDK index for the highest override, even if the launched VM is newer than IDEA.
    private static final Runtime.Version ALL_VERSIONS = Runtime.Version.parse(Integer.toString(Integer.MAX_VALUE));

    public record Call(String caller, String method) {}

    public static ClassModel read(Path entry, String binaryName) throws IOException {
        if (!binaryName.matches("[\\p{L}0-9_$]+(?:\\.[\\p{L}0-9_$]+)*")) {
            throw new IOException("Unsupported JVM class name");
        }
        String resource = binaryName.replace('.', '/') + ".class";
        if (Files.isDirectory(entry)) {
            Path file = entry.resolve(resource);
            if (Files.notExists(file)) return null;
            try (var input = Files.newInputStream(file)) {
                return parse(input, binaryName);
            }
        }
        try (var jar = new JarFile(entry.toFile(), false, JarFile.OPEN_READ, ALL_VERSIONS)) {
            return read(jar, binaryName);
        }
    }

    private static ClassModel read(JarFile jar, String name) throws IOException {
        String resource = name.replace('.', '/') + ".class";
        var member = jar.getJarEntry(resource);
        if (member == null) return null;
        if (!member.getRealName().equals(resource)) {
            throw new IOException("Version-dependent class in " + Path.of(jar.getName()).getFileName());
        }
        try (var input = jar.getInputStream(member)) {
            return parse(input, name);
        }
    }

    /** Verify nested source names against InnerClasses. A dollar in a binary name by itself
     * does not establish that it is an importable member of the outer class. */
    public static boolean definesImport(Path entry, String qualified) throws IOException {
        try (var jar = new JarFile(entry.toFile(), false, JarFile.OPEN_READ, ALL_VERSIONS)) {
            if (read(jar, qualified) != null) return true;
            String binary = qualified;
            for (int dot = binary.lastIndexOf('.'); dot > 0; dot = binary.lastIndexOf('.')) {
                binary = binary.substring(0, dot) + "$" + binary.substring(dot + 1);
                var model = read(jar, binary);
                if (model != null && matchesNestedName(model, qualified)) return true;
            }
            return false;
        }
    }

    private static boolean matchesNestedName(ClassModel model, String source) {
        var nested = model.findAttribute(Attributes.innerClasses());
        if (nested.isEmpty()) return false;
        String owner = model.thisClass().asInternalName();
        while (!owner.equals(source.replace('.', '/'))) {
            int split = source.lastIndexOf('.');
            if (split < 0) return false;
            String simple = source.substring(split + 1);
            String inner = owner;
            var parent = nested.get().classes().stream().filter(info ->
                info.innerClass().asInternalName().equals(inner) &&
                info.innerName().isPresent() && info.innerName().get().equalsString(simple))
                .findFirst().flatMap(info -> info.outerClass());
            if (parent.isEmpty()) return false;
            owner = parent.get().asInternalName();
            source = source.substring(0, split);
        }
        return true;
    }

    private static ClassModel parse(InputStream input, String name) throws IOException {
        int limit = 8 * 1024 * 1024;
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) throw new IOException("Class file exceeds inspection limit");
        var model = ClassFile.of().parse(bytes);
        if (!model.thisClass().asInternalName().equals(name.replace('.', '/'))) {
            throw new IOException("Unexpected class identity");
        }
        return model;
    }

    public static Set<String> declarations(ClassModel model) {
        var result = new LinkedHashSet<String>();
        for (var method : model.methods()) {
            result.add(method.methodName().stringValue() + method.methodType().stringValue());
        }
        return result;
    }

    /** Direct invoke instructions only. A constant pool entry alone does not establish a call site. */
    public static Set<Call> references(ClassModel consumer, String owner) {
        var calls = new LinkedHashSet<Call>();
        String internal = owner.replace('.', '/');
        for (var method : consumer.methods()) {
            method.code().ifPresent(code -> {
                for (var instruction : code) {
                    if (instruction instanceof InvokeInstruction invoke && invoke.owner().asInternalName().equals(internal)) {
                        calls.add(new Call(method.methodName().stringValue() + method.methodType().stringValue(),
                            invoke.name().stringValue() + invoke.type().stringValue()));
                    }
                }
            });
        }
        return calls;
    }
}
