package com.gying.movie.utils;

import com.gying.movie.entity.MovieMetadata;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class DriveTransferPolicyTest {
    private MovieMetadata movie(String region) {
        var movie = new MovieMetadata(); movie.setRegions(List.of(region)); return movie;
    }

    @ParameterizedTest
    @ValueSource(strings = {"大陆", "中国大陆", "中國大陸", "China", "CN", "Hong Kong", "Hong Kong SAR China",
            "HongKong", "台湾", "Taiwan", "TW", "Macau SAR China", "Macao", "MO", "美国 / 中国大陆", "日本、中国香港", "中华人民共和国", "中国香港特别行政区", "China (Mainland)", "US (CN)"})
    void domesticAndCoproductionsCannotTransferToQuark(String region) {
        assertTrue(DriveTransferPolicy.isDomestic(movie(region)));
        assertFalse(DriveTransferPolicy.allowed(movie(region), " quark "));
        assertThrows(IllegalStateException.class, () -> DriveTransferPolicy.requireAllowed(movie(region), "QUARK"));
        assertEquals(DriveTransferPolicy.MESSAGE, DriveTransferPolicy.userMessage(movie(region), "QUARK"));
        assertTrue(DriveTransferPolicy.allowed(movie(region), "BAIDU"));
        assertTrue(DriveTransferPolicy.allowed(movie(region), "XUNLEI"));
    }

    @Test void foreignChineseTitleAndLanguageDoNotImplyDomesticOrigin() {
        var movie = movie("美国"); movie.setTitleCn("测试中文片名"); movie.setLanguages(List.of("国语"));
        assertTrue(DriveTransferPolicy.allowed(movie, "QUARK"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "unknown", "未知", "未注明", "不详", "Other", "N/A", "未提供"})
    void unverifiedOriginCannotUseQuark(String region) {
        assertFalse(DriveTransferPolicy.allowed(movie(region), "QUARK"));
        assertEquals(DriveTransferPolicy.REGION_UNKNOWN_MESSAGE, DriveTransferPolicy.userMessage(movie(region), "QUARK"));
    }

    @Test void missingMetadataDoesNotAuthorizeQuark() {
        assertFalse(DriveTransferPolicy.allowed(null, "QUARK"));
        assertFalse(DriveTransferPolicy.allowed(new MovieMetadata(), "QUARK"));
        assertTrue(DriveTransferPolicy.allowed(null, "BAIDU"));
    }
    @Test void qqTemporaryScopeAllowsDomesticWithoutChangingPermanentPolicy() {
        var domestic = movie("中国大陆");
        assertTrue(DriveTransferPolicy.allowedQqTemporary(domestic, "QUARK"));
        assertDoesNotThrow(() -> DriveTransferPolicy.requireQqTemporaryAllowed(domestic, "QUARK"));
        assertFalse(DriveTransferPolicy.allowed(domestic, "QUARK"));
        assertTrue(DriveTransferPolicy.allowedQqTemporary(new MovieMetadata(), "QUARK"));
        assertFalse(DriveTransferPolicy.allowedQqTemporary(null, "QUARK"));
        domestic.setStatus("DELETED");
        assertFalse(DriveTransferPolicy.allowedQqTemporary(domestic, "QUARK"));
    }

}
