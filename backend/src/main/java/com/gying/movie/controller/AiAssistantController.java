package com.gying.movie.controller;
import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.security.RedisRateLimiter;
import com.gying.movie.service.impl.AiAssistantService;
import com.gying.movie.utils.AuthHelper;
import com.gying.movie.utils.AiBridgeAuth;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
public class AiAssistantController {
    private final AuthHelper auth; private final AiBridgeAuth internal;
    private final RedisRateLimiter limits; private final AiAssistantService assistant;
    private final com.gying.movie.service.impl.CatalogAiService catalog;
    @org.springframework.beans.factory.annotation.Autowired
    private com.gying.movie.service.impl.AiBridgePollingService polling;
    public AiAssistantController(AuthHelper auth, AiBridgeAuth internal, RedisRateLimiter limits, AiAssistantService assistant, com.gying.movie.service.impl.CatalogAiService catalog) {
        this.auth=auth; this.internal=internal; this.limits=limits; this.assistant=assistant; this.catalog=catalog;
    }
    @GetMapping("/api/ai/status")
    public Map<String, Object> status(@RequestHeader(value="Authorization", required=false) String token) {
        auth.requireUser(token); var status=new java.util.HashMap<String,Object>(assistant.availability());
        status.put("catalogAvailable",true); return status;
    }
    @PostMapping("/api/ai/query")
    public ResponseEntity<Map<String, Object>> query(@RequestBody JsonNode body, @RequestHeader(value="Authorization", required=false) String token) {
        var user=auth.requireUser(token);
        limits.require("ai-user", user.getId().toString(), 6, Duration.ofMinutes(1));
        JsonNode request=assistant.prepareRequest(user.getId(),body);
        Map<String,Object> result=catalog.answer(user.getId(),request);
        if(result!=null)return ResponseEntity.ok(assistant.rememberDirect(user.getId(),body,result));
        return ResponseEntity.accepted().body(assistant.submit(user.getId(), body));
    }
    @GetMapping("/api/ai/jobs/{id}")
    public Map<String, Object> job(@PathVariable String id, @RequestHeader(value="Authorization", required=false) String token) {
        return assistant.get(auth.requireUser(token).getId(), id);
    }
    @DeleteMapping("/api/ai/jobs/{id}")
    public Map<String,Object> cancel(@PathVariable String id, @RequestHeader(value="Authorization",required=false) String token) {
        return assistant.cancel(auth.requireUser(token).getId(),id);
    }
    @PostMapping("/api/internal/ai/jobs/{id}/renew")
    public Map<String,Object> renew(@PathVariable String id,@RequestBody JsonNode body,
            @RequestHeader(value="X-AI-Bridge-Token",required=false) String token) {
        internal.require(token); return assistant.renew(id,body.path("lease").asText());
    }
    @PostMapping("/api/internal/ai/heartbeat")
    public Map<String, Object> heartbeat(@RequestHeader(value="X-AI-Bridge-Token", required=false) String token) {
        internal.require(token); assistant.heartbeat(); return Map.of("ok",true);
    }
    @PostMapping("/api/internal/ai/claim")
    public Map<String, Object> claim(@RequestBody(required=false) JsonNode body,
            @RequestHeader(value="X-AI-Bridge-Token", required=false) String token) {
        internal.require(token); return assistant.claim(body!=null && body.path("leaseProtocol").asInt()==1);
    }
    public Map<String,Object> claim(String token) { return claim(null,token); }
    @PostMapping("/api/internal/ai/poll")
    public org.springframework.web.context.request.async.DeferredResult<Map<String, Object>> poll(
            @RequestBody JsonNode body, @RequestHeader(value="X-AI-Bridge-Token", required=false) String token) {
        internal.require(token);
        return polling.poll(body);
    }
    @PostMapping("/api/internal/ai/jobs/{id}")
    public Map<String, Object> complete(@PathVariable String id, @RequestBody JsonNode body, @RequestHeader(value="X-AI-Bridge-Token", required=false) String token) {
        internal.require(token);
        assistant.complete(id, body.path("lease").asText(), body.path("result")); return Map.of("ok", true);
    }
}
