package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipFile;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.ClassWriter;
import org.springframework.asm.Handle;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;

public final class CatalogClassTreeProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String hash(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256", "SUN").digest(content));
    }

    private static Map<String, Object> concatenation(byte[] content) {
        Map<String, Object> methods = new TreeMap<>();
        new ClassReader(content).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    private int conversions;
                    private final List<Map<String, Object>> sites = new ArrayList<>();

                    @Override public void visitMethodInsn(int opcode, String owner, String method, String type, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC && owner.equals("java/lang/String") && method.equals("valueOf")
                                && type.equals("(Ljava/lang/Object;)Ljava/lang/String;")) conversions++;
                    }

                    @Override public void visitInvokeDynamicInsn(String method, String type, Handle bootstrap, Object... arguments) {
                        if (bootstrap.getOwner().equals("java/lang/invoke/StringConcatFactory")) {
                            sites.add(Map.of("name", method, "descriptor", type, "bootstrap", bootstrap.getName(),
                                             "constants", List.of(arguments)));
                        }
                    }

                    @Override public void visitEnd() {
                        if (conversions != 0 || !sites.isEmpty()) methods.put(name + descriptor,
                            Map.of("objectToStringConversions", conversions, "sites", sites));
                    }
                };
            }
        }, 0);
        return methods;
    }

    private static Map<String, Object> compare(String name, byte[] original, byte[] rebuilt) throws Exception {
        Map<String, Object> before = CatalogClassContractProfile.normalized(original);
        Map<String, Object> after = CatalogClassContractProfile.normalized(rebuilt);
        boolean rawEqual = java.util.Arrays.equals(original, rebuilt);
        boolean verifiedAttributes = ((List<?>) before.get("unknownAttributes")).isEmpty()
                                  && ((List<?>) after.get("unknownAttributes")).isEmpty();
        boolean contractEqual = rawEqual || (before.equals(after) && verifiedAttributes);
        Map<String, Object> beforeConcatenation = concatenation(original), afterConcatenation = concatenation(rebuilt);
        Map<String, Object> changedMethods = new TreeMap<>();
        var names = new java.util.TreeSet<>(beforeConcatenation.keySet());
        names.addAll(afterConcatenation.keySet());
        for (String method : names) {
            Object beforeMethod = beforeConcatenation.getOrDefault(method, Map.of());
            Object afterMethod = afterConcatenation.getOrDefault(method, Map.of());
            if (!beforeMethod.equals(afterMethod)) changedMethods.put(method, Map.of("runtime", beforeMethod, "source", afterMethod));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("class", name);
        result.put("runtimeRawSha256", hash(original));
        result.put("sourceRawSha256", hash(rebuilt));
        result.put("rawEqual", rawEqual);
        result.put("runtimeNormalized", before);
        result.put("sourceNormalized", after);
        result.put("nonDebugContractEqual", contractEqual);
        result.put("debugOnlyDifference", !rawEqual && contractEqual);
        result.put("concatenationLoweringChanges", changedMethods);
        result.put("requiresBehavioralRegression", !contractEqual);
        return result;
    }

    private static byte[] fixture(boolean debugChange, boolean eagerConversion, String recipe) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(61, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "Fixture", null, "java/lang/Object", null);
        writer.visitSource(debugChange ? "Changed.java" : "Fixture.java", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "text", "(Ljava/lang/Object;)Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitVarInsn(Opcodes.ALOAD, 0);
        if (eagerConversion) method.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/String", "valueOf",
            "(Ljava/lang/Object;)Ljava/lang/String;", false);
        Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory", "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;", false);
        method.visitInvokeDynamicInsn("makeConcatWithConstants", eagerConversion ? "(Ljava/lang/String;)Ljava/lang/String;"
            : "(Ljava/lang/Object;)Ljava/lang/String;", bootstrap, recipe);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void selfTest() throws Exception {
        byte[] original = fixture(false, false, "prefix\u0001");
        var same = compare("Fixture", original, original);
        var debug = compare("Fixture", original, fixture(true, false, "prefix\u0001"));
        var conversion = compare("Fixture", original, fixture(false, true, "prefix\u0001"));
        var recipe = compare("Fixture", original, fixture(false, false, "changed\u0001"));
        if (!same.get("rawEqual").equals(true) || !same.get("nonDebugContractEqual").equals(true))
            throw new IllegalStateException("Identical classes must be proven equal");
        if (!debug.get("debugOnlyDifference").equals(true) || !debug.get("requiresBehavioralRegression").equals(false))
            throw new IllegalStateException("Debug-only differences must remain separate");
        if (!conversion.get("nonDebugContractEqual").equals(false) || !conversion.get("requiresBehavioralRegression").equals(true)
                || ((Map<?, ?>) conversion.get("concatenationLoweringChanges")).size() != 1)
            throw new IllegalStateException("Eager object conversion must not be normalized away");
        if (!recipe.get("nonDebugContractEqual").equals(false)
                || ((Map<?, ?>) recipe.get("concatenationLoweringChanges")).size() != 1)
            throw new IllegalStateException("Bootstrap recipe changes must remain visible");
        System.out.println("{\"selfTests\":4,\"passed\":true,\"productionReady\":false}");
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 1 && arguments[0].equals("self-test")) { selfTest(); return; }
        if (arguments.length != 4) throw new IllegalArgumentException("Use runtime JAR, compiled root, expected JAR SHA and new output");
        Path runtime = Path.of(arguments[0]).toRealPath(), classes = Path.of(arguments[1]).toRealPath();
        Path output = Path.of(arguments[3]);
        if (Files.exists(output) || !hash(Files.readAllBytes(runtime)).equals(arguments[2]))
            throw new IllegalStateException("Never replace output or compare a changed JAR");
        Map<String, byte[]> originals = new TreeMap<>();
        try (ZipFile archive = new ZipFile(runtime.toFile())) {
            var entries = archive.entries();
            var names = new java.util.HashSet<String>();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (!names.add(entry.getName())) throw new IllegalStateException("Duplicate runtime entry");
                if (!entry.isDirectory() && entry.getName().startsWith("com/gying/movie/") && entry.getName().endsWith(".class")) {
                    try (var stream = archive.getInputStream(entry)) { originals.put(entry.getName(), stream.readAllBytes()); }
                }
            }
        }
        Map<String, String> rebuilt = new TreeMap<>();
        try (var paths = Files.walk(classes)) {
            for (Path path : paths.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(".class")).toList()) {
                Path resolved = path.toRealPath();
                if (!resolved.startsWith(classes)) throw new IllegalStateException("Compiled class escapes its root");
                rebuilt.put(classes.relativize(path).toString().replace('\\', '/'), hash(Files.readAllBytes(path)));
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> missing = new ArrayList<>(), added = new ArrayList<>();
        for (var entry : originals.entrySet()) {
            String name = entry.getKey();
            if (!rebuilt.containsKey(name)) { missing.add(name); continue; }
            rows.add(compare(name, entry.getValue(), Files.readAllBytes(classes.resolve(name))));
        }
        for (String name : rebuilt.keySet()) if (!originals.containsKey(name)) added.add(name);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("runtimeJarSha256", arguments[2]);
        report.put("runtimeClasses", originals.size());
        report.put("sourceClasses", rebuilt);
        report.put("comparedClasses", rows.size());
        report.put("missingClasses", missing);
        report.put("addedClasses", added);
        report.put("rawEqualClasses", rows.stream().filter(row -> row.get("rawEqual").equals(true)).count());
        report.put("debugOnlyClasses", rows.stream().filter(row -> row.get("debugOnlyDifference").equals(true)).count());
        report.put("nonDebugChangedClasses", rows.stream().filter(row -> row.get("nonDebugContractEqual").equals(false)).count());
        report.put("concatenationChangedClasses", rows.stream().filter(row -> !((Map<?, ?>) row.get("concatenationLoweringChanges")).isEmpty()).count());
        report.put("classes", rows);
        report.put("scope", "Complete non-debug class comparison and concat diagnostics; code conversions remain changes, not equivalence proofs");
        report.put("productionReady", false);
        if (!hash(Files.readAllBytes(runtime)).equals(arguments[2])) throw new IllegalStateException("Runtime changed during comparison");
        Files.writeString(output, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
        System.out.println(MAPPER.writeValueAsString(Map.of("comparedClasses", rows.size(), "missingClasses", missing,
            "rawEqualClasses", report.get("rawEqualClasses"), "debugOnlyClasses", report.get("debugOnlyClasses"),
            "nonDebugChangedClasses", report.get("nonDebugChangedClasses"), "concatenationChangedClasses", report.get("concatenationChangedClasses"),
            "productionReady", false)));
    }
}
