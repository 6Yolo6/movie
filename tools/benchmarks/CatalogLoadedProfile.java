package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.utils.IcuPool;
import com.ibm.icu.text.BreakIterator;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.zip.ZipFile;

public final class CatalogLoadedProfile {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 6) throw new IllegalArgumentException("Use class hash origin mode input output");
        Class<?> target = Class.forName(arguments[0], false, CatalogLoadedProfile.class.getClassLoader());
        String location = target.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        String hash = classHash(target);
        if (!hash.equals(arguments[1]) || !location.equals(arguments[2])) {
            throw new IllegalStateException("Loaded class differs from the selected artifact: " + location + " " + hash);
        }
        ObjectNode provenance = MAPPER.createObjectNode().put("name", target.getName()).put("origin", location).put("sha256", hash);
        ObjectNode result;
        if (arguments[3].equals("unicode")) {
            result = unicode(target);
        } else if (arguments[3].equals("audit")) {
            result = MAPPER.createObjectNode().put("scope", "class-loading only");
        } else if (arguments[3].equals("contract") || arguments[3].equals("contract-shared")) {
            Class<?> profile = Class.forName("com.gying.movie.service.impl.CatalogResearchContractProfile");
            String[] contractArguments = {arguments[3].equals("contract") ? "standalone" : "shared", arguments[4], arguments[5]};
            profile.getMethod("main", String[].class).invoke(null, (Object) contractArguments);
            result = (ObjectNode) MAPPER.readTree(Path.of(arguments[5]).toFile());
        } else if (arguments[3].equals("sql-contract")) {
            Class<?> profile = Class.forName("com.gying.movie.service.impl.CatalogResearchSqlProfile");
            profile.getMethod("main", String[].class).invoke(null, (Object) Arrays.copyOfRange(arguments, 3, 6));
            result = (ObjectNode) MAPPER.readTree(Path.of(arguments[5]).toFile());
        } else {
            Class<?> profile = Class.forName("com.gying.movie.service.impl.CatalogSnapshotProfile");
            profile.getMethod("main", String[].class).invoke(null, (Object) Arrays.copyOfRange(arguments, 3, 6));
            result = (ObjectNode) MAPPER.readTree(Path.of(arguments[5]).toFile());
        }
        result.set("loadedClass", provenance);
        Files.writeString(Path.of(arguments[5]), MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(MAPPER.writeValueAsString(provenance));
    }

    private static String classHash(Class<?> target) throws Exception {
        String name = target.getName().replace('.', '/') + ".class";
        Path location = Path.of(target.getProtectionDomain().getCodeSource().getLocation().toURI());
        byte[] content;
        if (Files.isDirectory(location)) {
            content = Files.readAllBytes(location.resolve(name));
        } else {
            try (ZipFile archive = new ZipFile(location.toFile()); var stream = archive.getInputStream(archive.getEntry(name))) {
                content = stream.readAllBytes();
            }
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    @SuppressWarnings("unchecked")
    private static ObjectNode unicode(Class<?> target) throws Exception {
        Method tokens = target.getMethod("tokens", String.class);
        Field stopField = target.getDeclaredField("STOP");
        Field conceptsField = target.getDeclaredField("CONCEPTS");
        stopField.setAccessible(true);
        conceptsField.setAccessible(true);
        Set<String> stop = (Set<String>) stopField.get(null);
        List<List<String>> concepts = (List<List<String>>) conceptsField.get(null);
        List<String> corpus = new ArrayList<>(List.of("", " ", "\t\n", "电影 太空 123", "ＡＢＣ１２３", "e\u0301",
                "\uD800", "\uDC00", "\uD800x\uDC00", "\uDC00\uD800", "😀𠮷𐐀𞥐", "time travel", "\u0000\u001f",
                "a".repeat(5999) + "𐐀", "x".repeat(6000) + "太空", "e\u0301".repeat(4000), "的 和 the movie film"));
        corpus.add(null);
        for (int start = 0; start <= Character.MAX_CODE_POINT; start += 512) {
            StringBuilder text = new StringBuilder(1024);
            for (int codePoint = start; codePoint <= Character.MAX_CODE_POINT && codePoint < start + 512; codePoint++) {
                text.appendCodePoint(codePoint);
            }
            corpus.add(text.toString());
        }
        Random random = new Random(20261212L);
        for (int sample = 0; sample < 2000; sample++) {
            StringBuilder text = new StringBuilder();
            for (int offset = 0, length = random.nextInt(128); offset < length; offset++) text.append((char) random.nextInt(65536));
            corpus.add(text.toString());
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long returnedTokens = 0;
        try (var stream = new DigestOutputStream(java.io.OutputStream.nullOutputStream(), digest);
             var writer = MAPPER.createGenerator(stream)) {
            writer.writeStartArray();
            for (int index = 0; index < corpus.size(); index++) {
                String input = corpus.get(index);
                List<String> actual = (List<String>) tokens.invoke(null, input);
                List<String> expected = referenceTokens(input, stop, concepts);
                if (!actual.equals(expected)) throw new IllegalStateException("Tokenizer differs at corpus entry " + index);
                returnedTokens += actual.size();
                MAPPER.writeValue(writer, actual);
            }
            writer.writeEndArray();
        }
        return MAPPER.createObjectNode().put("scope", "Unicode correctness only; not a performance sample")
                .put("cases", corpus.size()).put("codePointsCovered", Character.MAX_CODE_POINT + 1)
                .put("returnedTokens", returnedTokens).put("referenceEqual", true)
                .put("digest", HexFormat.of().formatHex(digest.digest()));
    }

    private static List<String> referenceTokens(String input, Set<String> stop, List<List<String>> concepts) {
        String text = Normalizer.normalize(java.util.Objects.toString(input, ""), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if (text.length() > 6000) text = text.substring(0, 6000);
        String normalized = text;
        List<String> result = IcuPool.withChineseWordBreaker(iterator -> {
            List<String> found = new ArrayList<>();
            iterator.setText(normalized);
            int start = iterator.first();
            for (int end = iterator.next(); end != BreakIterator.DONE; start = end, end = iterator.next()) {
                String token = normalized.substring(start, end).trim();
                if (token.codePoints().anyMatch(Character::isLetterOrDigit) && !stop.contains(token)) found.add(token);
            }
            return found;
        });
        for (int index = 0; index < concepts.size(); index++) {
            boolean matched = false;
            for (String value : concepts.get(index)) if (text.contains(value)) { matched = true; break; }
            if (matched) result.add("concept:" + index);
        }
        return result;
    }
}
