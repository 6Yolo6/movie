package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.service.ISysConfigService;
import com.gying.movie.utils.ResourceHubHashUtils;
import java.net.URI;
import java.time.Instant;
import org.springframework.stereotype.Service;

/** An admin attests to one reviewed file and a specific temporary sharing scope. */
@Service
public class MaterialGrantService {
    private final ISysConfigService config;
    private final ObjectMapper mapper;

    public MaterialGrantService(ISysConfigService config, ObjectMapper mapper) {
        this.config = config;
        this.mapper = mapper;
    }

    public static String key(String shareId) {
        return "materials.guangya." + ResourceHubHashUtils.sha256(shareId);
    }

    public String digest(String shareId) {
        String raw = config.getConfigValue(key(shareId), "");
        if (raw == null || raw.isBlank()) return null;
        try {
            var grant = mapper.readTree(raw);
            String digest = grant.path("sha1").asText("");
            URI evidence = URI.create(grant.path("licenseURL").asText(""));
            if (!"VERIFIED".equals(grant.path("rightsStatus").asText())
                    || !"TEMP_SHARE".equals(grant.path("scope").asText())
                    || !"APPROVED".equals(grant.path("promotionStatus").asText())
                    || grant.path("holder").asText("").isBlank()
                    || !"https".equalsIgnoreCase(evidence.getScheme()) || evidence.getHost() == null
                    || !Instant.parse(grant.path("expiresAt").asText()).isAfter(Instant.now().plusSeconds(120))
                    || !digest.matches("[0-9a-f]{40}")) return null;
            return digest;
        } catch (Exception invalid) {
            return null;
        }
    }

    public boolean approved(String shareId, String digest) {
        return digest != null && digest.equals(digest(shareId));
    }

    public String grant(com.fasterxml.jackson.databind.JsonNode body) {
        String sourceUrl = body.path("sourceUrl").asText("").trim();
        if (!com.gying.movie.utils.GuangyaShareLinks.valid(sourceUrl)) throw new IllegalArgumentException("sourceUrl invalid");
        String shareId = com.gying.movie.client.GuangyaWebClient.shareId(sourceUrl);
        String sha1 = body.path("sha1").asText("").trim().toLowerCase(java.util.Locale.ROOT);
        String licenseUrl = body.path("licenseURL").asText("").trim();
        String holder = body.path("holder").asText("").trim();
        String expiresAt = body.path("expiresAt").asText("").trim();
        java.net.URI evidence;
        java.time.Instant expiry;
        try {
            evidence = java.net.URI.create(licenseUrl);
            expiry = java.time.Instant.parse(expiresAt);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("grant fields invalid", invalid);
        }
        if (!sha1.matches("[0-9a-f]{40}") || holder.isBlank() || !"https".equalsIgnoreCase(evidence.getScheme())
                || evidence.getHost() == null || evidence.getUserInfo() != null
                || !expiry.isAfter(java.time.Instant.now().plusSeconds(120))) throw new IllegalArgumentException("grant fields invalid");
        var grant = mapper.createObjectNode().put("rightsStatus", "VERIFIED").put("promotionStatus", "APPROVED")
                .put("scope", "TEMP_SHARE").put("holder", holder).put("sha1", sha1)
                .put("licenseURL", licenseUrl).put("expiresAt", expiry.toString());
        try {
            if (!config.updateConfig(key(shareId), mapper.writeValueAsString(grant))) {
                throw new IllegalStateException("grant persistence was rejected");
            }
        }
        catch (IllegalArgumentException invalid) { throw invalid; }
        catch (Exception error) { throw new IllegalStateException("grant persistence failed", error); }
        return shareId;
    }
}
