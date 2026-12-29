package com.gying.movie.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.entity.*;
import com.gying.movie.service.*;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ResourceHubReviewTest {
    @Mock AuthHelper auth;
    @Mock IResourceHubTaskService tasks;
    @Mock IResourceDiscoveryResultService discoveries;
    @Mock IResourceLinkService links;
    @InjectMocks ResourceHubAdminController controller;

    @Test void discoveryReviewFiltersBeforePagingAndKeepsTemporaryRowsHidden() {
        var visible = new ResourceDiscoveryResult();
        visible.setFailureReason("full\nreason");
        var hidden = new ResourceDiscoveryResult();
        hidden.setSourceRef("BAIDU_TEMP:test");
        when(discoveries.page(any(Page.class), any(QueryWrapper.class)))
                .thenReturn(new Page<ResourceDiscoveryResult>().setRecords(List.of(visible, hidden)));
        var result = controller.discoveries(7L, 9L, " m ", null, null, null, "desc", 1, 20, "admin");
        verify(auth).requireAdmin("admin");
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(discoveries).page(any(Page.class), query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("source_ref", "id =", "resource_link_id =", "movie_id =")
                .doesNotContain("status =");
        assertThat(query.getValue().getParamNameValuePairs().values()).contains(7L, 9L, "m");
        assertThat(result.getData().getRecords()).containsExactly(visible);
    }

    @Test void taskReviewStillRedactsMaterialPayloadAndLinkReviewOmitsSecrets() {
        var task = new ResourceHubTask();
        task.setTaskType("QQ_MATERIAL_TRANSFER");
        task.setPayload("private");
        when(tasks.page(any(Page.class), any(QueryWrapper.class)))
                .thenReturn(new Page<ResourceHubTask>().setRecords(List.of(task)));
        controller.tasks(8L, "m", null, null, 1, 20, "admin");
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(tasks).page(any(Page.class), query.capture());
        assertThat(query.getValue().getSqlSegment()).contains("id =", "movie_id =");
        assertThat(query.getValue().getParamNameValuePairs().values()).contains(8L, "m");
        assertThat(task.getPayload()).isNull();
        controller.reviewLink(9L, "m", "admin");
        verify(auth, times(2)).requireAdmin("admin");
        verify(links).getOne(query.capture());
        assertThat(query.getValue().getSqlSelect()).contains("last_check_error").doesNotContain("url", "code", "uploader_id");
        assertThat(query.getValue().getSqlSegment()).contains("deleted_at IS NULL", "movie_id =", "id =");
    }
}
