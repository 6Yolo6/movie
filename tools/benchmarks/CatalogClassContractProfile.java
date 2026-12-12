package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.springframework.asm.Attribute;
import org.springframework.asm.ByteVector;
import org.springframework.asm.ClassReader;
import org.springframework.asm.ClassVisitor;
import org.springframework.asm.ClassWriter;
import org.springframework.asm.FieldVisitor;
import org.springframework.asm.Handle;
import org.springframework.asm.Label;
import org.springframework.asm.MethodVisitor;
import org.springframework.asm.Opcodes;
import org.springframework.asm.Type;

public final class CatalogClassContractProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LEGACY = "com/gying/movie/service/impl/CatalogTextIndex$Posting";

    private static String hash(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256", "SUN").digest(content));
    }

    private static Map<String, Object> normalized(byte[] content) throws Exception {
        List<String> unknown = new ArrayList<>();
        ClassWriter writer = new ClassWriter(0);
        ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public void visitSource(String source, String debug) { }
            @Override public void visitAttribute(Attribute attribute) {
                unknown.add("class:" + attribute.type);
                super.visitAttribute(attribute);
            }
            @Override public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                return new FieldVisitor(Opcodes.ASM9, super.visitField(access, name, descriptor, signature, value)) {
                    @Override public void visitAttribute(Attribute attribute) {
                        unknown.add("field:" + name + ":" + attribute.type);
                        super.visitAttribute(attribute);
                    }
                };
            }
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, name, descriptor, signature, exceptions)) {
                    @Override public void visitLineNumber(int line, Label start) { }
                    @Override public void visitLocalVariable(String localName, String localDescriptor, String localSignature,
                                                             Label start, Label end, int index) { }
                    @Override public void visitAttribute(Attribute attribute) {
                        unknown.add("method:" + name + ":" + attribute.type);
                        super.visitAttribute(attribute);
                    }
                };
            }
        };
        new ClassReader(content).accept(visitor, 0);
        return Map.of("sha256", hash(writer.toByteArray()), "unknownAttributes", unknown);
    }

    private static List<String> references(byte[] content) throws Exception {
        List<String> result = new ArrayList<>();
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(content))) {
            if (input.readInt() != 0xcafebabe) throw new IllegalArgumentException("Not a class file");
            input.readUnsignedShort();
            if (input.readUnsignedShort() != 61) throw new IllegalArgumentException("Use Java 17 class files");
            int count = input.readUnsignedShort();
            for (int index = 1; index < count; index++) {
                int tag = input.readUnsignedByte();
                switch (tag) {
                    case 1 -> {
                        String value = input.readUTF();
                        if (value.equals(LEGACY)) result.add("binary-name");
                        if (value.equals(LEGACY.replace('/', '.'))) result.add("dotted-name");
                        if (value.contains("L" + LEGACY + ";") || value.contains("L" + LEGACY + "<")) result.add("descriptor-or-signature");
                    }
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> input.skipNBytes(4);
                    case 5, 6 -> { input.skipNBytes(8); index++; }
                    case 7, 8, 16, 19, 20 -> input.skipNBytes(2);
                    case 15 -> input.skipNBytes(3);
                    default -> throw new IllegalArgumentException("Unknown class constant-pool tag");
                }
            }
        }
        return result.stream().distinct().toList();
    }

    private static byte[] fixture(String mutation) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(61, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "Fixture", null, "java/lang/Object", null);
        writer.visitSource(mutation.equals("debug") ? "Changed.java" : "Fixture.java", null);
        writer.visitNestMember(mutation.equals("nest") ? "Fixture$Changed" : "Fixture$Nested");
        var annotation = writer.visitAnnotation("LFixtureMarker;", true);
        annotation.visit("value", mutation.equals("annotation") ? "changed" : "original");
        annotation.visitEnd();
        String target = mutation.equals("prefix") ? LEGACY + "List" : LEGACY;
        if (mutation.equals("reference") || mutation.equals("prefix")) {
            writer.visitField(Opcodes.ACC_PUBLIC, "reference", "L" + target + ";", null, null).visitEnd();
            writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "literal", "Ljava/lang/String;",
                             null, target.replace('/', '.')).visitEnd();
        }
        if (mutation.equals("unicode")) writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "unicode", "Ljava/lang/String;", null, "中文\u0000\uD800").visitEnd();
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "value", "(I)I", null, null);
        method.visitParameter(mutation.equals("parameter") ? "changed" : "value", 0);
        method.visitCode();
        Label start = new Label(), end = new Label();
        method.visitLabel(start);
        method.visitLineNumber(mutation.equals("debug") ? 200 : 20, start);
        if (mutation.equals("reference") || mutation.equals("prefix")) {
            method.visitLdcInsn(Type.getObjectType(target));
            method.visitInsn(Opcodes.POP);
        }
        method.visitInsn(mutation.equals("code") ? Opcodes.ICONST_2 : Opcodes.ICONST_1);
        method.visitInsn(Opcodes.IRETURN);
        method.visitLabel(end);
        method.visitLocalVariable(mutation.equals("debug") ? "changedLocal" : "value", "I", null, start, end, 0);
        method.visitMaxs(1, 1);
        method.visitEnd();
        method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "text", "(I)Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitVarInsn(Opcodes.ILOAD, 0);
        Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC, "java/lang/invoke/StringConcatFactory", "makeConcatWithConstants",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/invoke/CallSite;", false);
        method.visitInvokeDynamicInsn("makeConcatWithConstants", "(I)Ljava/lang/String;", bootstrap,
                                      mutation.equals("recipe") ? "changed\u0001" : "prefix\u0001");
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
        if (mutation.equals("unknown")) writer.visitAttribute(new Attribute("FixtureOpaque") {
            @Override protected ByteVector write(ClassWriter owner, byte[] code, int length, int stack, int locals) {
                return new ByteVector().putByte(1);
            }
        });
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void selfTest() throws Exception {
        Map<String, Object> original = normalized(fixture("original"));
        if (!original.equals(normalized(fixture("debug")))) throw new IllegalStateException("Debug-only change was not excluded");
        for (String mutation : List.of("code", "parameter", "annotation", "nest", "recipe")) {
            if (original.get("sha256").equals(normalized(fixture(mutation)).get("sha256")))
                throw new IllegalStateException("Meaningful class contract was erased: " + mutation);
        }
        if (((List<?>) normalized(fixture("unknown")).get("unknownAttributes")).isEmpty())
            throw new IllegalStateException("Unknown attributes must remain unverified");
        if (!references(fixture("prefix")).isEmpty() || !references(fixture("unicode")).isEmpty())
            throw new IllegalStateException("Constant-pool prefix or modified UTF-8 handling is incorrect");
        if (!references(fixture("reference")).containsAll(List.of("binary-name", "dotted-name", "descriptor-or-signature")))
            throw new IllegalStateException("Typed or literal class reference was missed");
        System.out.println("{\"selfTests\":10,\"passed\":true,\"productionReady\":false}");
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 1 && arguments[0].equals("self-test")) { selfTest(); return; }
        if (arguments.length != 4) throw new IllegalArgumentException("Use current JAR, compiled source root, JAR SHA and output");
        Path runtime = Path.of(arguments[0]);
        if (!hash(Files.readAllBytes(runtime)).equals(arguments[2])) throw new IllegalStateException("The production JAR changed");
        Path classes = Path.of(arguments[1]);
        List<Map<String, Object>> compared = new ArrayList<>();
        List<Map<String, Object>> classReferences = new ArrayList<>();
        List<String> resourceReferences = new ArrayList<>();
        Map<String, Object> legacyShape = new LinkedHashMap<>();
        int classCount = 0;
        try (ZipFile archive = new ZipFile(runtime.toFile())) {
            var entries = archive.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                byte[] content;
                try (var input = archive.getInputStream(entry)) { content = input.readAllBytes(); }
                if (content.length > 8 * 1024 * 1024) throw new IllegalArgumentException("Unexpectedly large runtime entry");
                if (entry.getName().startsWith("com/gying/movie/") && entry.getName().endsWith(".class")) {
                    classCount++;
                    List<String> found = references(content);
                    if (!found.isEmpty()) classReferences.add(Map.of("class", entry.getName(), "kinds", found));
                    if (entry.getName().startsWith("com/gying/movie/security/ApiSecurityFilter")) {
                        byte[] rebuilt = Files.readAllBytes(classes.resolve(entry.getName()));
                        Map<String, Object> original = normalized(content), source = normalized(rebuilt);
                        compared.add(Map.of("class", entry.getName(), "runtimeRawSha256", hash(content), "sourceRawSha256", hash(rebuilt),
                            "runtimeNormalized", original, "sourceNormalized", source,
                            "nonDebugContractEqual", original.equals(source) && ((List<?>) original.get("unknownAttributes")).isEmpty()));
                    }
                    if (entry.getName().equals(LEGACY + ".class")) {
                        new ClassReader(content).accept(new ClassVisitor(Opcodes.ASM9) {
                            @Override public void visit(int version, int access, String name, String signature, String parent, String[] interfaces) {
                                legacyShape.put("name", name);
                                legacyShape.put("record", (access & Opcodes.ACC_RECORD) != 0);
                                legacyShape.put("interfaces", List.of(interfaces));
                            }
                            @Override public void visitInnerClass(String name, String outer, String inner, int access) {
                                if (name.equals(LEGACY)) {
                                    legacyShape.put("privateNested", (access & Opcodes.ACC_PRIVATE) != 0);
                                    legacyShape.put("staticNested", (access & Opcodes.ACC_STATIC) != 0);
                                    legacyShape.put("outer", outer);
                                }
                            }
                        }, 0);
                    }
                } else {
                    String text = new String(content, StandardCharsets.ISO_8859_1);
                    if (text.contains(LEGACY) || text.contains(LEGACY.replace('/', '.'))) resourceReferences.add(entry.getName());
                }
            }
        }
        if (classCount != 485 || compared.size() != 4 || legacyShape.isEmpty()) throw new IllegalStateException("Runtime scope differs");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("runtimeJarSha256", arguments[2]);
        report.put("classesScanned", classCount);
        report.put("securityClasses", compared);
        report.put("excludedDebugAttributes", List.of("SourceFile/SourceDebugExtension", "LineNumberTable", "LocalVariableTable/LocalVariableTypeTable"));
        report.put("methodParametersAnnotationsBootstrapAndNestPreserved", true);
        report.put("legacyShape", legacyShape);
        report.put("legacyClassReferences", classReferences);
        report.put("legacyResourceReferences", resourceReferences);
        report.put("scope", "Class contract and static/literal references only; no arbitrary dynamic reflection or deployment authorization");
        report.put("productionReady", false);
        if (!hash(Files.readAllBytes(runtime)).equals(arguments[2])) throw new IllegalStateException("Runtime input changed");
        Files.writeString(Path.of(arguments[3]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report) + "\n");
        System.out.println(MAPPER.writeValueAsString(Map.of("securityClasses", compared, "legacyShape", legacyShape,
                "legacyClassReferences", classReferences, "legacyResourceReferences", resourceReferences, "productionReady", false)));
    }
}
