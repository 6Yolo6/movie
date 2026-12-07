package com.gying.movie.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.MovieMetadata;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class XunleiMovieDirectoryTest {
    private final RestTemplate template = new RestTemplate();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(template).build();
    private XunleiClient client() {
        var properties = new ResourceHubProperties();
        properties.getXunlei().setEnabled(true);
        properties.getXunlei().setAuthorization("Bearer fixture-token");
        properties.getXunlei().setCaptchaToken("fixture-captcha");
        properties.getXunlei().setTokenStatePath("");
        var builder = mock(RestTemplateBuilder.class, RETURNS_SELF); when(builder.build()).thenReturn(template);
        return new XunleiClient(builder, new ObjectMapper(), properties);
    }
    private MovieMetadata movie() {
        var movie = new MovieMetadata(); movie.setCategory("mv"); movie.setTitleCn("银翼杀手2049"); movie.setYear(2017); return movie;
    }
    private void scan(String targetId) {
        get("/share?", "{\"files\":[{\"id\":\"one\",\"name\":\"银翼杀手2049.2017\",\"kind\":\"drive#folder\"},{\"id\":\"two\",\"name\":\"银翼杀手2099.2025\",\"kind\":\"drive#folder\"}]}");
        get("parent_id=one", "{\"files\":[{\"id\":\"" + targetId + "\",\"name\":\"银翼杀手2049.2017.mkv\",\"kind\":\"drive#file\",\"mime_type\":\"video/mp4\"}]}");
        get("parent_id=two", "{\"files\":[{\"id\":\"episode\",\"name\":\"S01E01.mkv\",\"kind\":\"drive#file\",\"mime_type\":\"video/mp4\"}]}");
    }
    private void get(String path, String response) {
        server.expect(requestTo(containsString(path))).andExpect(method(HttpMethod.GET)).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }
    @Test void selectsOnlyMovieVideoIdsAfterTwoCompleteReadOnlyScans() {
        scan("video"); scan("video");
        var share = client().selectMovieShare("https://pan.xunlei.com/s/source", movie(), null);
        assertEquals(java.util.List.of("video"), share.fileIds());
        assertEquals(1, share.groups().size()); server.verify();
    }
    @Test void changedIdsStopBeforeAnyDestinationWrite() {
        scan("video"); scan("replacement");
        assertThrows(IllegalStateException.class, () -> client().restoreMovie("https://pan.xunlei.com/s/source", "/target", movie(), null));
        server.verify();
    }
    @Test void repeatedPageTokenStopsBeforeAnyDestinationWrite() {
        get("/share?", "{\"files\":[],\"next_page_token\":\"again\"}");
        get("page_token=again", "{\"files\":[],\"next_page_token\":\"again\"}");
        assertThrows(IllegalStateException.class, () -> client().restoreMovie("https://pan.xunlei.com/s/source", "/target", movie(), null));
        server.verify();
    }
}
