package com.gying.movie.client;

import com.gying.movie.entity.MovieMetadata;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MovieDirectorySelectorTest {
    private MovieMetadata movie() {
        var movie = new MovieMetadata(); movie.setCategory("mv"); movie.setTitleCn("银翼杀手2049");
        movie.setTitleEn("Blade Runner 2049"); movie.setYear(2017); return movie;
    }
    private MovieDirectorySelector.Directory directory(String id, String path, String name) {
        return new MovieDirectorySelector.Directory(id, path, List.of(name));
    }
    @Test void numericTitleAndReleaseYearAreSeparateForEveryDrive() {
        var selector = new MovieDirectorySelector(null);
        assertEquals("correct", selector.select(movie(), null, List.of(
                directory("wrong", "银翼杀手2099.2025", "S01E01.mkv"),
                directory("correct", "合集/银翼杀手2049.2017", "银翼杀手2049.2017.1080p.mkv"))));
    }
    @Test void wrongReleaseYearAndEpisodesCannotBeMatched() {
        var selector = new MovieDirectorySelector(null);
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(directory("wrong", "银翼杀手2049.2020", "银翼杀手2049.mkv"))));
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(directory("wrong", "银翼杀手2049.2017", "S01E01.mkv"))));
    }
    @Test void qualityNumbersCannotHideWrongYearAndPartialTitlesCannotMatch() {
        var selector = new MovieDirectorySelector(null);
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(directory("wrong", "银翼杀手2049.2018.1080p", "银翼杀手2049.2018.1080p.mkv"))));
        var target = movie(); target.setTitleCn("英雄"); target.setTitleEn(null); target.setYear(2020);
        assertThrows(IllegalStateException.class, () -> selector.select(target, null,
                List.of(directory("wrong", "超级英雄.2020", "超级英雄.2020.mkv"))));
    }
    @Test void resolutionIsNotASequelButAnActualSequelIsRejected() {
        var selector = new MovieDirectorySelector(null);
        assertEquals("correct", selector.select(movie(), null,
                List.of(directory("correct", "银翼杀手2049 4K高码", "银翼杀手2049.2017.2160p.mkv"))));
        var target = movie(); target.setTitleCn("英雄"); target.setTitleEn(null); target.setYear(2020);
        assertThrows(IllegalStateException.class, () -> selector.select(target, null,
                List.of(directory("wrong", "英雄2.2020", "英雄2.2020.mkv"))));
    }
    @Test void ambiguityAndInsufficientEvidenceFailClosed() {
        var selector = new MovieDirectorySelector(null);
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null, List.of(
                directory("one", "银翼杀手2049.2017", "银翼杀手2049.mkv"),
                directory("two", "Blade.Runner.2049.2017", "Blade.Runner.2049.mkv"))));
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), "银翼杀手2049", List.of(directory("one", "", "unknown.mkv"), directory("two", "", "other.mkv"))));
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), "银翼杀手2049", List.of(directory("one", "", "unknown.mkv"))));
    }
    @Test void aMatchingAncestorOrMixedMovieFilesCannotExpandTheScope() {
        var selector = new MovieDirectorySelector(null);
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(directory("wrong", "银翼杀手2049/其他电影", "1080p.mkv"))));
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(new MovieDirectorySelector.Directory("wrong", "银翼杀手2049.2017", List.of("银翼杀手2049.mkv", "其他电影.mkv")))));
    }
    @Test void aCollectionLabelCannotAuthorizeGenericRootVideos() {
        var selector = new MovieDirectorySelector(null);
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), "银翼杀手2049 合集",
                List.of(directory("wrong", "", "1080p.mkv"))));
        assertThrows(IllegalStateException.class, () -> selector.select(movie(), null,
                List.of(directory("wrong", "银翼杀手2049 全集", "银翼杀手2049.2017.mkv"))));
    }
    @Test void abbreviatedCandidatesUseTheSharedModelOnlyAfterPrechecks() {
        var ai = mock(MovieDirectoryAiClient.class);
        when(ai.select(any(), any(), any(), any(), anyInt(), anyList())).thenReturn("one");
        var selector = new MovieDirectorySelector(ai);
        assertEquals("one", selector.select(movie(), "银翼杀手2049", List.of(directory("one", "银Y杀S.2017", "银Y杀S.2017.mkv"))));
        verify(ai).select(eq("银翼杀手2049"), any(), any(), eq(2017), eq(1), anyList());
    }
    @Test void unrelatedFullTitlesNeverReachTheModelDespiteAClaimedSourceTitle() {
        var ai = mock(MovieDirectoryAiClient.class);
        var selector = new MovieDirectorySelector(ai);
        var target = movie(); target.setTitleCn("英雄"); target.setTitleEn(null); target.setYear(2020);
        assertThrows(IllegalStateException.class, () -> selector.select(target, "英雄", List.of(directory("wrong", "超级英雄.2020", "超级英雄.2020.mkv"))));
        verifyNoInteractions(ai);
    }
}
