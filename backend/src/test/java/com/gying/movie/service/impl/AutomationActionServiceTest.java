package com.gying.movie.service.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.gying.movie.client.SocialPublisherClient;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AutomationActionServiceTest {
    final IMovieMetadataService movies = mock(IMovieMetadataService.class);
    final IResourceLinkService links = mock(IResourceLinkService.class);
    final ISocialPublishTargetService targets = mock(ISocialPublishTargetService.class);
    final ISocialPostLogService logs = mock(ISocialPostLogService.class);
    final IQqChannelPostLogService channels = mock(IQqChannelPostLogService.class);
    final IMovieSourceIdentityService identities = mock(IMovieSourceIdentityService.class);
    final ResourceHubProperties config = mock(ResourceHubProperties.class);
    final GyingSourceWorkflowService gying = mock(GyingSourceWorkflowService.class);
    final SocialPublisherClient client = mock(SocialPublisherClient.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final SocialPublishingService social = new SocialPublishingService(targets, logs, client, jdbc);
    final AutomationActionService service = new AutomationActionService(
            movies, links, targets, logs, channels, identities, config, gying, social);
    final ResourceLink link = new ResourceLink();
    final SocialPublishTarget target = new SocialPublishTarget();
    final SocialPostLog log = new SocialPostLog();

    @BeforeEach void setUp() {
        var movie = new MovieMetadata();
        movie.setId("film"); movie.setTitleCn("测试片");
        when(movies.getOne(any(Wrapper.class))).thenReturn(movie);
        link.setId(9L); link.setMovieId("film"); link.setProvider("QUARK"); link.setSource("RESOURCE_HUB");
        link.setUrl("https://pan.quark.cn/s/example");
        when(links.list(any(Wrapper.class))).thenReturn(List.of(link));
        when(links.getById(9L)).thenReturn(link);
        target.setId(7L); target.setName("site"); target.setPlatform("WEIBO"); target.setEnabled(true);
        when(targets.list(any(Wrapper.class))).thenReturn(List.of(target));
        when(targets.getById(7L)).thenReturn(target);
        log.setId(11L); log.setTargetId(7L); log.setResourceLinkId(9L); log.setMovieId("film");
        log.setPlatform("WEIBO"); log.setStatus("PREPARE_FAILED");
        when(logs.getById(11L)).thenReturn(log);
        when(client.publish(11L)).thenReturn(Map.of("status","POSTED","detail","private"));
    }

    @AfterEach void close() { social.shutdown(); }

    AutomationActionService.Confirmation confirm(int index) {
        var action = service.options("film").get(index);
        return new AutomationActionService.Confirmation("film", action, true, action.forum());
    }

    @Test void sendsOnlyTheSelectedResourceWithoutAdvancingAnotherMovie() {
        when(logs.save(any(SocialPostLog.class))).thenAnswer(call -> {
            SocialPostLog selected = call.getArgument(0);
            assertEquals("film", selected.getMovieId());
            assertEquals(9L, selected.getResourceLinkId());
            selected.setId(11L);
            return true;
        });
        var command = confirm(1);
        assertEquals("SEND", command.choice().kind());
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("film", command.choice(), false, null)));
        assertEquals(Map.of("status", "POSTED"), service.execute(command));
        verify(client).publish(11L);
        verify(jdbc, never()).queryForList(anyString(), any(Object[].class));
    }

    @Test void retriesExactLogAndRejectsStaleOrUncertainResults() {
        when(logs.list(any(Wrapper.class))).thenReturn(List.of(log));
        var command = confirm(1);
        assertEquals("RETRY", command.choice().kind());
        assertEquals(Map.of("status","POSTED"), service.execute(command));
        for (String status : List.of("POSTED","UNKNOWN","FAILED","PUBLISHING","PREPARING","OTHER")) {
            log.setStatus(status);
            assertEquals("BLOCKED", confirm(1).choice().kind());
            assertThrows(ResponseStatusException.class, () -> service.execute(command));
        }
        log.setStatus("PREPARE_FAILED");
        for (String reason : List.of("CLEANUP_UNCONFIRMED", "结果不明", "OUTCOME_UNKNOWN")) {
            log.setErrorMessage(reason);
            assertThrows(ResponseStatusException.class, () -> service.execute(command));
        }
        verify(client, times(1)).publish(11L);
        verify(logs, never()).save(any(SocialPostLog.class));
    }

    @Test void disabledTargetWrongFilmAndMissingForumCannotSend() {
        var command = confirm(1);
        target.setEnabled(false);
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        target.setEnabled(true);
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("other", command.choice(), true, null)));
        target.setPlatform("TIEBA"); target.setTargetRef("测试吧");
        var tieba = confirm(1);
        assertThrows(ResponseStatusException.class, () -> service.execute(
                new AutomationActionService.Confirmation("film", tieba.choice(), true, "其他吧")));
        target.setPlatform("QQ_CHANNEL");
        assertEquals("CHECK_LEGACY", confirm(1).choice().reason());
        verifyNoInteractions(client);
    }

    @Test void syncRequiresSingleMappingAndRechecksShare() {
        assertEquals("SYNC_DISABLED", confirm(0).choice().reason());
        when(config.isDriveGyingPublishEnabled("QUARK")).thenReturn(true);
        assertEquals("CHECK_MAPPING", confirm(0).choice().reason());
        when(identities.count(any(Wrapper.class))).thenReturn(1L);
        var command = confirm(0);
        when(gying.publishResourceToGying(link)).thenReturn(true);
        assertEquals("SYNCED", service.execute(command).get("status"));
        link.setUrl("https://example.org/s/test");
        assertThrows(ResponseStatusException.class, () -> service.execute(command));
        verify(gying).publishResourceToGying(link);
    }
}
