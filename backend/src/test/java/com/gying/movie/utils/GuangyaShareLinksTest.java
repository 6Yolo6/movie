package com.gying.movie.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class GuangyaShareLinksTest {

    @Test
    void acceptsDocumentedHttpsShareLinksWithDefaultPort() {
        for (String url : List.of(
                "https://www.guangyapan.com/s/public-source",
                "HTTPS://WWW.GUANGYAPAN.COM/s/public_source-1",
                "https://www.guangyapan.com/s/public-source/",
                "https://www.guangyapan.com:443/s/public-source?code=AB12",
                "https://www.guangyapan.com/s/public-source?code=AB12#preview",
                " https://www.guangyapan.com/s/public-source ")) {
            assertTrue(GuangyaShareLinks.valid(url), url);
        }
    }

    @Test
    void rejectsOtherSchemesPortsAuthoritiesAndPaths() {
        assertFalse(GuangyaShareLinks.valid(null));
        assertFalse(GuangyaShareLinks.valid(""));
        assertFalse(GuangyaShareLinks.valid("   "));
        for (String url : List.of(
                "http://www.guangyapan.com/s/source",
                "ftp://www.guangyapan.com/s/source",
                "//www.guangyapan.com/s/source",
                "https://www.guangyapan.com:80/s/source",
                "https://www.guangyapan.com:444/s/source",
                "https://www.guangyapan.com.evil.test/s/source",
                "https://sub.www.guangyapan.com/s/source",
                "https://www.guangyapan.com@evil.test/s/source",
                "https://user@www.guangyapan.com/s/source",
                "https://www.guangyapan.com:443.evil.test/s/source",
                "https://evil.test/www.guangyapan.com/s/source",
                "https://evil.test/?redirect=https://www.guangyapan.com/s/source",
                "https://www.guangyapan.com/?share=/s/source",
                "https://www.guangyapan.com/#/s/source",
                "https://www.guangyapan.com/s/",
                "https://www.guangyapan.com/s/source/other",
                "https://www.guangyapan.com/s/../other",
                "https://www.guangyapan.com/s/source%zz",
                "https://www.guangyapan.com/s/ source")) {
            assertFalse(GuangyaShareLinks.valid(url), url);
        }
    }

    @Test
    void rejectsRawAndEncodedControlsAndSlashes() {
        String share = "https://www.guangyapan.com/s/source";
        for (String url : List.of(
                "\n" + share, share + "\r", share + "?code=AB\t12",
                share + (char) 0, share + (char) 0x7F,
                share + "?code=AB%0a12", share + "#preview%00",
                share + "%2Fother", share + "%5Cother",
                share + "?code=AB%2f12", share + "?code=AB%5c12")) {
            assertFalse(GuangyaShareLinks.valid(url), "crafted share URI");
        }
    }
}
