package com.gying.movie.dto;

/** A live directory observation bound to a stored share. Never return the URL or extraction code. */
public record ShareCheck(Long resourceId, String movieId, String provider, String urlHash, ShareStatus status) {
    public enum ShareStatus { AVAILABLE, UNAVAILABLE, INDETERMINATE }
}
