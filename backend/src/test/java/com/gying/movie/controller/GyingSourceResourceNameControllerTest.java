package com.gying.movie.controller;

import com.gying.movie.client.GyingSourceClient;
import com.gying.movie.entity.ResourceLink;
import com.gying.movie.service.IMovieMetadataService;
import com.gying.movie.service.IResourceLinkService;
import com.gying.movie.service.impl.GyingSourceWorkflowService;
import com.gying.movie.utils.AuthHelper;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GyingSourceResourceNameControllerTest {
    @Test void renamesOnlyTheSelectedExistingResourceThroughTheAuthenticatedWorkflow() throws Exception {
        var workflow=mock(GyingSourceWorkflowService.class); var auth=mock(AuthHelper.class);
        var controller=new GyingSourceAdminController(mock(GyingSourceClient.class),mock(IMovieMetadataService.class),mock(IResourceLinkService.class),auth,workflow);
        var done=new CountDownLatch(1);
        when(workflow.synchronizeStoredResourceName(any())).thenAnswer(call->{
            ResourceLink requested=call.getArgument(0); assertEquals(29400L,requested.getId()); assertNull(requested.getUrl());
            done.countDown(); return Map.of("resourceId",29400L,"gyingStatus","UPDATED");
        });
        try {
            var reply=controller.synchronizeResourceName(29400L,"fixture-admin");
            assertEquals(200,reply.getStatusCode().value());
            assertTrue(done.await(2,TimeUnit.SECONDS)); verify(auth).requireAdmin("fixture-admin");
            verify(workflow).synchronizeStoredResourceName(any()); verifyNoMoreInteractions(workflow);
        } finally { controller.shutdownWorkflowExecutor(); }
    }
    @Test void rejectsMissingAuthorizationAndInvalidIdsBeforeSchedulingAnyWrite() {
        var workflow=mock(GyingSourceWorkflowService.class); var auth=mock(AuthHelper.class);
        var controller=new GyingSourceAdminController(mock(GyingSourceClient.class),mock(IMovieMetadataService.class),mock(IResourceLinkService.class),auth,workflow);
        try {
            doThrow(new IllegalStateException("admin required")).when(auth).requireAdmin(null);
            assertThrows(IllegalStateException.class,()->controller.synchronizeResourceName(29400L,null));
            assertEquals(400,controller.synchronizeResourceName(-1L,"fixture-admin").getStatusCode().value());
            verifyNoInteractions(workflow);
        } finally { controller.shutdownWorkflowExecutor(); }
    }
}
