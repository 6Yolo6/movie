package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.controller.FilePosterController;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FilePosterControllerTest {
    @TempDir Path directory;
    private FilePosterStore store;
    private MockMvc mvc;
    private FilePosterStore.Metadata metadata;
    private final byte[] image = "abcdefgh1234".getBytes(StandardCharsets.UTF_8);
    private static final String URL = "/media/mv/fixture/poster.png";
    private static final String KEY = "mv/fixture/poster.png";

    @BeforeEach
    void initialize() throws Exception {
        store = new FilePosterStore(directory.resolve("poster-files"), new ObjectMapper(), Clock.systemUTC(), path -> { }, phase -> { });
        metadata = store.put(KEY, new ByteArrayInputStream(image), image.length, "image/webp", "source-etag", 1700000000123L,
                Map.of("X-Amz-Meta-Fixture", "kept", "Content-Language", "zh"));
        mvc = MockMvcBuilders.standaloneSetup(new FilePosterController(store)).build();
    }

    @Test
    void readsExactBytesAuthoritativeMimeMetadataAndStrongValidator() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isOk()).andExpect(content().bytes(image))
                .andExpect(header().string("Content-Type", "image/webp"))
                .andExpect(header().string("ETag", "\"source-etag\""))
                .andExpect(header().longValue("Content-Length", image.length))
                .andExpect(header().string("Last-Modified", "Tue, 14 Nov 2023 22:13:20 GMT"))
                .andExpect(header().string("X-Amz-Meta-Fixture", "kept"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));
        mvc.perform(head(URL)).andExpect(status().isOk()).andExpect(content().bytes(new byte[0]))
                .andExpect(header().longValue("Content-Length", image.length));
    }

    @Test
    void conditionalRequestsUseTheSourceValidator() throws Exception {
        for (String etag : new String[]{"\"source-etag\"", "W/\"source-etag\"", "\"other\", W/\"source-etag\"", "*"})
            mvc.perform(get(URL).header("If-None-Match", etag)).andExpect(status().isNotModified()).andExpect(content().bytes(new byte[0]));
        mvc.perform(get(URL).header("If-Match", "\"other\"")).andExpect(status().isPreconditionFailed());
        mvc.perform(get(URL).header("If-Match", "*")).andExpect(status().isOk());
        mvc.perform(get(URL).header("If-Match", "W/\"source-etag\"")).andExpect(status().isPreconditionFailed());
        mvc.perform(get(URL).header("If-Modified-Since", "Tue, 14 Nov 2023 22:13:20 GMT")).andExpect(status().isNotModified());
        mvc.perform(get(URL).header("If-Unmodified-Since", "Tue, 14 Nov 2023 22:13:19 GMT")).andExpect(status().isPreconditionFailed());
        mvc.perform(get(URL).header("If-Match", "\"source-etag\"").header("If-Unmodified-Since", "Tue, 14 Nov 2023 22:13:19 GMT"))
                .andExpect(status().isOk());
        mvc.perform(get(URL).header("If-None-Match", "\"other\"").header("If-Modified-Since", "Tue, 14 Nov 2023 22:13:20 GMT"))
                .andExpect(status().isOk());
    }

    @Test
    void rangesPreserveBytesAndHandleUnsatisfiableAndMultipartRequests() throws Exception {
        mvc.perform(get(URL).header("Range", "bytes=1-3")).andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 1-3/12")).andExpect(content().string("bcd"));
        mvc.perform(get(URL).header("Range", "bytes=-4")).andExpect(status().isPartialContent()).andExpect(content().string("1234"));
        mvc.perform(get(URL).header("Range", "bytes=100-200")).andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */12"));
        var multipart = mvc.perform(get(URL).header("Range", "bytes=0-1,5-6")).andExpect(status().isPartialContent()).andReturn().getResponse();
        assertTrue(multipart.getContentType().startsWith("multipart/byteranges;"));
        assertTrue(multipart.getContentAsString().contains("bytes 0-1/12"));
        assertTrue(multipart.getContentAsString().contains("bytes 5-6/12"));
        assertTrue(multipart.getContentAsString().contains("ab"));
        assertTrue(multipart.getContentAsString().contains("fg"));
    }

    @Test
    void ifRangeDistinguishesStrongValidatorsAndDates() throws Exception {
        mvc.perform(get(URL).header("Range", "bytes=1-3").header("If-Range", "\"source-etag\""))
                .andExpect(status().isPartialContent()).andExpect(content().string("bcd"));
        mvc.perform(get(URL).header("Range", "bytes=1-3").header("If-Range", "\"other\""))
                .andExpect(status().isOk()).andExpect(content().bytes(image));
        mvc.perform(get(URL).header("Range", "bytes=1-3").header("If-Range", "Tue, 14 Nov 2023 22:13:20 GMT"))
                .andExpect(status().isPartialContent()).andExpect(content().string("bcd"));
        for (String validator : new String[]{"W/\"source-etag\"", "invalid-date", "Tue, 14 Nov 2023 22:13:21 GMT"})
            mvc.perform(get(URL).header("Range", "bytes=1-3").header("If-Range", validator))
                    .andExpect(status().isOk()).andExpect(content().bytes(image));
    }

    @Test
    void sameSecondSameSizeRewriteNeverProducesAStaleNotModified() throws Exception {
        byte[] replaced = "ZYXWVUTS4321".getBytes(StandardCharsets.UTF_8);
        store.put(KEY, new ByteArrayInputStream(replaced), replaced.length, "image/jpeg", "changed-etag", metadata.modifiedMillis());
        mvc.perform(get(URL).header("If-None-Match", "\"source-etag\""))
                .andExpect(status().isOk()).andExpect(header().string("ETag", "\"changed-etag\""))
                .andExpect(content().bytes(replaced)).andExpect(content().contentType("image/jpeg"));
    }

    @Test
    void privateNamespacesAndTraversalRemainUnavailable() throws Exception {
        store.put("private/photo.png", image, "image/png");
        for (String path : new String[]{"/media/private/photo.png", "/media/mv/../fixture/poster.png", "/media/mv/fixture/data.txt", "/media/mv/missing.png"})
            mvc.perform(get(path)).andExpect(status().isNotFound());
        mvc.perform(post(URL)).andExpect(status().isMethodNotAllowed());
    }

    @Test
    void clientQueryParametersCannotOverrideResponseHeaders() throws Exception {
        mvc.perform(get(URL).param("response-content-type", "text/html").param("list-type", "2"))
                .andExpect(status().isOk()).andExpect(content().contentType("image/webp")).andExpect(content().bytes(image));
    }

    @Test
    void corruptedBytesAreNotReturnedAsAnImageOrMissingObject() throws Exception {
        Path blob = directory.resolve("poster-files/blobs").resolve(store.blobLocation(metadata));
        Files.write(blob, "badbadbadbad".getBytes(StandardCharsets.UTF_8));
        mvc.perform(get(URL)).andExpect(status().isServiceUnavailable()).andExpect(content().bytes(new byte[0]));
        Files.delete(blob);
        mvc.perform(get(URL)).andExpect(status().isServiceUnavailable());
    }

    @Test
    void missingStoreDirectoryIsAnOutageRatherThanAMissingImage() throws Exception {
        Path manifests = directory.resolve("poster-files/metadata");
        Files.move(manifests, manifests.resolveSibling("saved-metadata"));
        mvc.perform(get(URL)).andExpect(status().isServiceUnavailable());
    }

    @Test
    void routeIsAbsentUntilFileStorageIsExplicitlyEnabled() {
        var context = new ApplicationContextRunner().withUserConfiguration(FilePosterController.class);
        context.run(application -> assertTrue(application.getBeansOfType(FilePosterController.class).isEmpty()));
        context.withPropertyValues("app.poster-files.enabled=true")
                .run(application -> assertTrue(application.getBeansOfType(FilePosterController.class).isEmpty()));
        context.withBean(FilePosterStore.class, () -> store)
                .withPropertyValues("app.poster-files.enabled=true", "app.poster-files.read-enabled=true")
                .run(application -> assertEquals(1, application.getBeansOfType(FilePosterController.class).size()));
    }
}
