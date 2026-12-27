package com.gying.movie.service;

import com.gying.movie.dto.MovieSearchCandidate;
import com.gying.movie.dto.ResourceHubMetadataSyncRequest;
import com.gying.movie.dto.TmdbSyncResult;
import com.gying.movie.entity.MovieMetadata;
import com.gying.movie.entity.ResourceHubTask;
import java.util.List;

public interface ITmdbMetadataSyncService {
    ResourceHubTask enqueue(ResourceHubMetadataSyncRequest request);

    ResourceHubTask enqueueAutomatic(String source);

    ResourceHubTask enqueueUpdates(java.util.List<String> sources);

    TmdbSyncResult runTask(Long taskId);

    MovieMetadata syncBestByKeyword(String keyword);

    MovieMetadata syncExactByKeyword(String keyword);

    MovieMetadata syncSelectedCandidate(MovieSearchCandidate candidate);

    /** A confirmed remote ID still needs a matching premiere year before any metadata write. */
    final class TvYearConflict extends IllegalStateException {
        public TvYearConflict() { super("Exact TV premiere year missing or different"); }
    }

    /** Exact TV identity only; ambiguous local records require review. */
    MovieMetadata syncExactTv(long tmdbId, Integer expectedYear);

    List<MovieSearchCandidate> searchCandidatesByKeyword(String keyword, int limit);
}
