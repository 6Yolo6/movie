package com.gying.movie.controller;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.dto.AuthUser;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.service.impl.AiAssistantService;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.AiBridgeAuth;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class AiAssistantControllerTest {
 @Test void longPollingRequiresTheDedicatedBridgeCredential() {
  var service=mock(AiAssistantService.class);var auth=mock(AuthHelper.class);
  var controller=new AiAssistantController(auth,new AiBridgeAuth("fixture-only-dedicated-ai-credential-0001"),mock(RedisRateLimiter.class),service,mock(com.gying.movie.service.impl.CatalogAiService.class));
  var polling=mock(com.gying.movie.service.impl.AiBridgePollingService.class);
  org.springframework.test.util.ReflectionTestUtils.setField(controller,"polling",polling);
  var body=new ObjectMapper().createObjectNode().put("appliedVersion",18);
  assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.poll(body,"wrong")).getStatusCode().value());
  verifyNoInteractions(polling,service);
  controller.poll(body,"fixture-only-dedicated-ai-credential-0001");verify(polling).poll(body);
 }
 @Test void renewalProtocolAndCancelRequireTheirRespectiveIdentities() {
  var mapper=new ObjectMapper();var service=mock(AiAssistantService.class);var auth=mock(AuthHelper.class);
  var internal=new AiBridgeAuth("fixture-only-dedicated-ai-credential-0001");
  var controller=new AiAssistantController(auth,internal,mock(RedisRateLimiter.class),service,mock(com.gying.movie.service.impl.CatalogAiService.class));
  var protocol=mapper.createObjectNode().put("leaseProtocol",1);
  assertThrows(ResponseStatusException.class,()->controller.claim(protocol,"wrong"));verifyNoInteractions(service);
  controller.claim(protocol,"fixture-only-dedicated-ai-credential-0001");verify(service).claim(true);
  controller.claim("fixture-only-dedicated-ai-credential-0001");verify(service).claim(false);
  assertThrows(ResponseStatusException.class,()->controller.renew("job",mapper.createObjectNode().put("lease","lease"),"wrong"));
  controller.renew("job",mapper.createObjectNode().put("lease","lease"),"fixture-only-dedicated-ai-credential-0001");verify(service).renew("job","lease");
  when(auth.requireUser("owner")).thenReturn(new AuthUser(1L,"owner","USER"));controller.cancel("job","owner");verify(service).cancel(1L,"job");
 }
 @Test void requiresUserSessionBeforeQueueingAndDedicatedBridgeTokenForInternalRoutes() {
  var auth=mock(AuthHelper.class);var limits=mock(RedisRateLimiter.class);var service=new AiAssistantService(new ObjectMapper());
  var internal=new AiBridgeAuth("fixture-only-dedicated-ai-credential-0001");
  var catalog=mock(com.gying.movie.service.impl.CatalogAiService.class);
  when(catalog.answer(any(),any())).thenReturn(null);
  var controller=new AiAssistantController(auth,internal,limits,service,catalog);
  when(auth.requireUser(null)).thenThrow(new ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED));
  assertThrows(ResponseStatusException.class,()->controller.query(new ObjectMapper().createObjectNode().put("message","星际穿越"),null));
  assertEquals(401,assertThrows(ResponseStatusException.class,()->controller.claim("wrong")).getStatusCode().value());
  assertTrue(controller.claim("fixture-only-dedicated-ai-credential-0001").isEmpty());
  when(auth.requireUser("owner")).thenReturn(new AuthUser(1L,"owner","USER"));
  var response=controller.query(new ObjectMapper().createObjectNode().put("message","星际穿越"),"owner");assertEquals(202,response.getStatusCode().value());
  assertNotNull(response.getBody().get("jobId"));
  verify(limits).require(eq("ai-user"),eq("1"),eq(6),any());
  when(catalog.answer(eq(1L),any())).thenReturn(java.util.Map.of("status","SUCCEEDED","result",java.util.Map.of("answer","fixture complete recall")));
  var immediate=controller.query(new ObjectMapper().createObjectNode().put("message","我想看蜘蛛侠"),"owner");
  assertEquals(200,immediate.getStatusCode().value());assertEquals("SUCCEEDED",immediate.getBody().get("status"));
  assertThrows(ResponseStatusException.class,()->controller.query(new ObjectMapper().createObjectNode().put("message","蜘蛛侠").put("unknown",1),"owner"));
 }
}
