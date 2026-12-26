package com.gying.movie.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.gying.movie.service.impl.MaterialGrantService;
import com.gying.movie.utils.AuthHelper;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@RestController
@RequestMapping("/api/admin/materials/grants")
public class MaterialGrantController {
    private final AuthHelper auth;
    private final MaterialGrantService grants;

    public MaterialGrantController(AuthHelper auth, MaterialGrantService grants) {
        this.auth = auth;
        this.grants = grants;
    }

    @PutMapping
    public ResponseEntity<Map<String, Object>> save(
            @RequestBody JsonNode body,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        auth.requireAdmin(authorization);
        try {
            String shareId = grants.grant(body == null ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode() : body);
            return ResponseEntity.ok(Map.of("status", "SAVED", "shareId", shareId));
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, invalid.getMessage());
        }
    }
}
