package com.gying.movie.controller;

import com.gying.movie.client.XunleiClient;
import com.gying.movie.dto.ShareCheck;
import com.gying.movie.dto.ShareCheck.ShareStatus;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.SocialPublishingService;
import com.gying.movie.utils.InternalAuthHelper;
import com.gying.movie.utils.ResourceHubHashUtils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class XunleiShareCheckControllerTest {
    private static final String URL = "https://pan.xunlei.com/s/example?pwd=Ab42";
    private final InternalAuthHelper auth = new InternalAuthHelper();
    private final IResourceLinkService links = mock(IResourceLinkService.class);
    private final XunleiClient client = mock(XunleiClient.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final XunleiShareCheckController controller = new XunleiShareCheckController(auth, links, client);

    @org.junit.jupiter.api.BeforeEach void setup() {
        ReflectionTestUtils.setField(auth, "internalToken", "general");
        ReflectionTestUtils.setField(auth, "publisherToken", "publisher");
    }

    @AfterEach void shutdown() {
        controller.stop();
    }

    private ResourceLink row() {
        var link = new ResourceLink();
        link.setId(42L);
        link.setMovieId("movie");
        link.setProvider("XUNLEI");
        link.setUrl(URL);
        link.setCode("Ab42");
        return link;
    }

    @Test void requiresInternalAuthAndOnlyAcceptsResourceId() {
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> controller.check(null, 42L, request)).getStatusCode());
        assertEquals(HttpStatus.UNAUTHORIZED, assertThrows(ResponseStatusException.class,
                () -> controller.check("general", 42L, request)).getStatusCode());
        assertThrows(ResponseStatusException.class, () -> auth.requireInternal("publisher"));
        assertThrows(ResponseStatusException.class, () -> controller.check("publisher", 0L, request));
        request.setQueryString("url=anything");
        assertThrows(ResponseStatusException.class, () -> controller.check("publisher", 42L, request));
        request.setQueryString(null);
        request.setContent(new byte[]{1});
        assertThrows(ResponseStatusException.class, () -> controller.check("publisher", 42L, request));
        verifyNoInteractions(links, client);
    }

    @Test void usesRecheckablePublishingCriteriaAndReturnsOnlyBoundResult() {
        when(links.getOne(any())).thenReturn(row());
        when(client.checkPublicationShare(URL, "Ab42")).thenReturn(ShareStatus.AVAILABLE);
        var response = controller.check("publisher", 42L, request);
        assertEquals("OK", response.getCode());
        assertEquals(new ShareCheck(42L, "movie", "XUNLEI", ResourceHubHashUtils.sha256(URL), ShareStatus.AVAILABLE),
                response.getData());
        verify(links, times(2)).getOne(argThat(query -> query.getSqlSegment().contains(SocialPublishingService.RECHECKABLE_LINK)));
        verify(client).checkPublicationShare(URL, "Ab42");
        verifyNoMoreInteractions(links, client);
    }

    @Test void skipsUnselectableOrNonXunleiLinks() {
        var badUrl = row();
        badUrl.setUrl("https://pan.xunlei.com.invalid/s/id");
        var wrongProvider = row();
        wrongProvider.setProvider("QUARK");
        when(links.getOne(any())).thenReturn(null, badUrl, wrongProvider);
        for (int i = 0; i < 3; i++) {
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                    () -> controller.check("publisher", 42L, request)).getStatusCode());
        }
        verifyNoInteractions(client);
    }

    @Test void rejectsStaleResultIfShareChangedMidCheck() {
        var changed = row();
        changed.setCode("Re89");
        when(links.getOne(any())).thenReturn(row(), changed);
        when(client.checkPublicationShare(URL, "Ab42")).thenReturn(ShareStatus.AVAILABLE);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> controller.check("publisher", 42L, request)).getStatusCode());
    }

    @Test void withholdsProviderErrorsAndDistinguishesUncertaintyFromUnavailable() {
        when(links.getOne(any())).thenReturn(row());
        when(client.checkPublicationShare(URL, "Ab42")).thenThrow(new IllegalStateException(URL))
                .thenReturn(ShareStatus.UNAVAILABLE);
        var result = controller.check("publisher", 42L, request);
        assertEquals(ShareStatus.INDETERMINATE, result.getData().status());
        assertFalse(result.toString().contains("Ab42"));
        assertEquals(ShareStatus.UNAVAILABLE, controller.check("publisher", 42L, request).getData().status());
    }
}
