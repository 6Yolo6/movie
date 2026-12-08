package com.gying.movie.service.impl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

public final class PosterCopyAudit {
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 3 || !arguments[0].matches("[0-9a-f]{12}"))
            throw new IllegalArgumentException("Expected owned verification run ID, manifest and result paths");
        Path parent = Path.of("/poster-copy");
        if (!Files.readString(parent.resolve(".copy-run-id")).equals(arguments[0]))
            throw new IllegalStateException("Verification volume ownership marker does not match");
        if (Files.getFileStore(parent).type().equals("9p")) throw new IllegalStateException("Native verification volume required");
        ObjectMapper mapper = new ObjectMapper();
        FilePosterStore store = new FilePosterStore(parent.resolve("data").toString(), mapper);
        long started = System.nanoTime();
        int objects = 0;
        long bytes = 0;
        try (JsonParser parser = mapper.createParser(Path.of(arguments[1]).toFile())) {
            if (parser.nextToken() != JsonToken.START_ARRAY) throw new IllegalArgumentException("Invalid object manifest");
            while (parser.nextToken() == JsonToken.START_OBJECT) {
                JsonNode item = mapper.readTree(parser);
                JsonNode representation = item.path("representation");
                try (var image = store.open(item.path("key").asText())) {
                    image.verify();
                    var metadata = image.metadata();
                    Map<String, String> headers = new HashMap<>();
                    representation.path("headers").fields().forEachRemaining(field -> headers.put(field.getKey(), field.getValue().asText()));
                    if (metadata.bytes() != item.path("bytes").asLong() || !metadata.sha256().equals(item.path("sha256").asText())
                            || !metadata.etag().equals(representation.path("etag").asText())
                            || !metadata.contentType().equals(representation.path("contentType").asText())
                            || metadata.modifiedMillis() != representation.path("modifiedMillis").asLong()
                            || !metadata.headers().equals(headers)) throw new IllegalStateException("Original object manifest and Java file reader differ");
                    objects++;
                    bytes += metadata.bytes();
                }
                if (objects % 1000 == 0) System.out.println(mapper.writeValueAsString(Map.of("verifiedObjects", objects, "verifiedBytes", bytes)));
            }
            if (parser.currentToken() != JsonToken.END_ARRAY || parser.nextToken() != null)
                throw new IllegalArgumentException("Truncated or appended object manifest");
        }
        long pending;
        try (var entries = Files.list(parent.resolve("data/pending"))) { pending = entries.count(); }
        if (pending != 0) throw new IllegalStateException("Verification volume contains unresolved mirror markers");
        Map<String, Object> result = Map.of("runId", arguments[0], "verifiedObjects", objects, "verifiedBytes", bytes,
                "pendingMarkers", pending, "elapsedMillis", (System.nanoTime() - started) / 1000000,
                "maxHeapBytes", Runtime.getRuntime().maxMemory(), "productionChanged", false, "cutoverApproved", false);
        Files.writeString(Path.of(arguments[2]), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
        System.out.println(mapper.writeValueAsString(result));
    }
}
