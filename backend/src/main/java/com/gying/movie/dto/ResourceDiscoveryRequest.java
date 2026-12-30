package com.gying.movie.dto;

import lombok.Data;

@Data
public class ResourceDiscoveryRequest {
    private String movieId;
    private String movieTitle;
    private String keyword;
    private String source;
    private Integer maxResults;
    private Boolean refresh;
    private Boolean runNow;
    private Boolean deferTransfer;
    /** Optional provider scope; omitted requests retain the existing multi-provider behavior. */
    private java.util.List<String> providers;
    /** Optional internal hint to skip redundant GYING page fetches within the same multi-keyword request. */
    private Boolean skipGying;
    /** Selects the configured supplemental channels for the last interactive search. */
    private Boolean telegramOnly;
}
