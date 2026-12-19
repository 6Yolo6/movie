package com.gying.movie.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Independent QQ-only native provider; stopping admission leaves cleanup operational. */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "resource-hub.guangya")
public class GuangyaProperties {
    private boolean enabled = false;
    private boolean cleanupEnabled = true;
    private String sessionStatePath = "/app/data/guangya/session.enc";
    private String sessionKeyPath = "/app/data/guangya/session.key";
    private String expectedAccountId = "";
    private String temporaryParentId = "";
    private int timeoutSeconds = 20;
    private int maxPages = 100;
    private int maxEntries = 10000;
    private int maxDepth = 12;
    private int pollAttempts = 30;
    private long pollIntervalMs = 1000;
    private int retentionSeconds = 60;
    @Override public String toString() { return "GuangyaProperties[redacted]"; }
}
