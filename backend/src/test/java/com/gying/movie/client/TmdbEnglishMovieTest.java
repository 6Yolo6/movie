package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withTooManyRequests;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.gying.movie.config.ResourceHubProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

class TmdbEnglishMovieTest {
    private static final String BASE = "https://api.themoviedb.org/3/movie/";

    @Test
    void englishLookupIsCachedAndCallersCannotMutateTheCachedIdentity() {
        Fixture f = new Fixture();
        f.server.expect(requestTo(url(1623160))).andRespond(withSuccess(
                "{\"id\":1623160,\"title\":\"Proxies\",\"original_title\":\"En nombre de otro\",\"release_date\":\"2026-12-11\",\"nested\":{\"value\":1}}",
                MediaType.APPLICATION_JSON));
        ObjectNode first = (ObjectNode) f.client.fetchEnglishMovie(1623160);
        first.put("title", "Caller mutation");
        ((ObjectNode) first.path("nested")).put("value", 2);
        ObjectNode second = (ObjectNode) f.client.fetchEnglishMovie(1623160);
        assertEquals("Proxies", second.path("title").asText());
        assertEquals(1, second.path("nested").path("value").asInt());
        second.put("original_title", "Other mutation");
        assertEquals("En nombre de otro", f.client.fetchEnglishMovie(1623160).path("original_title").asText());
        f.server.verify();
    }

    @Test
    void failureIsBrieflyCachedWithoutTheConfiguredCrawlerRetryLoop() {
        Fixture f = new Fixture();
        f.server.expect(requestTo(url(1623160))).andRespond(withTooManyRequests().header("Retry-After", "30"));
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            assertThrows(IllegalStateException.class, () -> f.client.fetchEnglishMovie(1623160));
            assertThrows(IllegalStateException.class, () -> f.client.fetchEnglishMovie(1623160));
        });
        f.server.verify();
    }

    @Test
    void optionalLookupsDoNotRetainEveryMovieForever() {
        Fixture f = new Fixture();
        for (long id = 1; id <= 65; id++) {
            f.server.expect(requestTo(url(id))).andRespond(withSuccess("{\"id\":" + id + "}", MediaType.APPLICATION_JSON));
        }
        f.server.expect(requestTo(url(1))).andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        for (long id = 1; id <= 65; id++) f.client.fetchEnglishMovie(id);
        assertEquals(65, f.client.fetchEnglishMovie(65).path("id").asLong());
        assertEquals(1, f.client.fetchEnglishMovie(1).path("id").asLong());
        f.server.verify();
    }

    private static String url(long id) {
        return BASE + id + "?api_key=fixture-key&language=en-US";
    }

    private static final class Fixture {
        final MockRestServiceServer server;
        final TmdbClient client;

        Fixture() {
            ResourceHubProperties properties = new ResourceHubProperties();
            properties.getTmdb().setApiKey("fixture-key");
            properties.getTmdb().setRequestIntervalMs(0);
            properties.getTmdb().setMaxRetries(5);
            RestTemplate rest = new RestTemplate();
            server = MockRestServiceServer.bindTo(rest).build();
            client = new TmdbClient(rest, new ObjectMapper(), properties);
        }
    }
}
