package dev.scpk.idea;

import java.io.IOException;
import java.io.InputStream;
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
            var member = jar.getJarEntry(resource);
            if (member == null) return null;
            if (!member.getRealName().equals(resource)) {
                throw new IOException("Version-dependent class in " + entry.getFileName());
            }
            try (var input = jar.getInputStream(member)) {
                return parse(input, binaryName);
            }
        }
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
