package com.gying.movie.controller;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.dto.ResourceReportAdminDTO;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.entity.ResourceReport;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.IResourceReportService;
import com.gying.movie.utils.AuthHelper;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class ResourceListControllerTest {
    @Mock AuthHelper auth;
    @Mock IResourceLinkService links;
    @Mock IResourceReportService reports;
    @Mock IMovieMetadataService movies;
    @InjectMocks ResourceLinkController resources;
    @InjectMocks AdminResourceReportController reportController;
    @Captor ArgumentCaptor<QueryWrapper<ResourceLink>> resourceFilters;
    @Captor ArgumentCaptor<QueryWrapper<ResourceReport>> reportFilters;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(resources, reportController).build();
    }

    @AfterEach
    void close() {
        resources.shutdownRepairInvalidExecutor();
    }

    @Test
    void personalSearchBindsTheKeywordAndAlwaysUsesTheSignedInOwner() throws Exception {
        when(auth.requireUser("member")).thenReturn(new AuthUser(7L, "fixture", "USER"));
        when(links.pageWithLabels(eq(2), eq(5), any())).thenReturn(new Page<>(2, 5, 7));
        mvc.perform(get("/api/resources/mine").header("Authorization", "member")
                        .param("status", "0").param("linkStatus", "INVALID").param("movieId", "film")
                        .param("keyword", " O'Brien ").param("page", "2").param("size", "5")
                        .param("uploaderId", "99").param("includeDeleted", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.current").value(2))
                .andExpect(jsonPath("$.total").value(7));
        verify(links).pageWithLabels(eq(2), eq(5), resourceFilters.capture());
        var query = resourceFilters.getValue();
        assertThat(query.getSqlSegment()).contains("rl.status =", "rl.audit_status =", "rl.link_status =",
                "rl.movie_id =", "rl.uploader_id =", "movie.title_en LIKE").doesNotContain("O'Brien", "reporter.");
        assertThat(query.getParamNameValuePairs().values()).contains("ACTIVE", 0, "INVALID", "film", 7L, "%O'Brien%");
        verifyNoMoreInteractions(links, movies, reports);
    }

    @Test
    void adminCanIncludeDeletedRowsAndCombineResourceFilters() throws Exception {
        when(links.pageWithLabels(eq(1), eq(20), any())).thenReturn(new Page<>());
        mvc.perform(get("/api/resources/admin/all").header("Authorization", "admin")
                        .param("includeDeleted", "true").param("status", "2").param("movieId", "film")
                        .param("type", " disk ").param("provider", "QUARK").param("linkStatus", "NORMAL")
                        .param("keyword", "昵称"))
                .andExpect(status().isOk());
        verify(auth).requireAdmin("admin");
        verify(links).pageWithLabels(eq(1), eq(20), resourceFilters.capture());
        var query = resourceFilters.getValue();
        assertThat(query.getSqlSegment()).contains("rl.type =", "rl.provider =", "rl.link_status =", "uploader.nickname LIKE")
                .doesNotContain("rl.status =", "rl.uploader_id =");
        assertThat(query.getParamNameValuePairs().values()).contains(2, "film", "DISK", "QUARK", "NORMAL", "%昵称%");
        verifyNoMoreInteractions(links, movies, reports);
    }

    @Test
    void reportSearchUsesOnePageAndReturnsTheExistingLabels() throws Exception {
        var row = new ResourceReportAdminDTO();
        row.setReporterName("reporter");
        row.setMovieTitle("片名");
        var result = new Page<ResourceReportAdminDTO>(1, 20, 1);
        result.setRecords(List.of(row));
        when(reports.pageWithLabels(eq(1), eq(20), any())).thenReturn(result);
        mvc.perform(get("/api/admin/resource-reports").header("Authorization", "admin")
                        .param("status", "PENDING").param("provider", "BAIDU")
                        .param("linkStatus", "INVALID").param("keyword", "reporter"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.records[0].reporterName").value("reporter"))
                .andExpect(jsonPath("$.records[0].movieTitle").value("片名"));
        verify(auth).requireAdmin("admin");
        verify(reports).pageWithLabels(eq(1), eq(20), reportFilters.capture());
        var query = reportFilters.getValue();
        assertThat(query.getSqlSegment()).contains("report.status =", "rl.provider =", "rl.link_status =",
                "reporter.username LIKE", "uploader.nickname LIKE");
        assertThat(query.getParamNameValuePairs().values()).contains("PENDING", "BAIDU", "INVALID", "%reporter%");
        verifyNoMoreInteractions(links, movies, reports);
    }

    @Test
    void invalidTypeStopsBeforeAnyListRead() throws Exception {
        mvc.perform(get("/api/resources/admin/all").header("Authorization", "admin").param("type", "unknown"))
                .andExpect(status().isBadRequest());
        verify(auth).requireAdmin("admin");
        verifyNoInteractions(links, movies, reports);
    }

    @Test
    void insufficientPermissionStopsBeforeAnyListRead() throws Exception {
        when(auth.requireAdmin("member")).thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN));
        when(auth.requireUser(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        mvc.perform(get("/api/resources/mine")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/resources/admin/all").header("Authorization", "member"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/resource-reports").header("Authorization", "member"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(links, movies, reports);
    }
}
