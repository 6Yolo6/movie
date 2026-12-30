package com.gying.movie.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.client.PanSouClient.LinkCheckResult;
import com.gying.movie.config.ResourceHubProperties;
import com.gying.movie.dto.DiscoveredResource;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PanSouClientTest {

    @Test
    void recognizesGuangyaSourcesByUrlAndFiltersBeforeLimit() throws Exception {
        var root = new ObjectMapper().readTree("""
                {"data":{"results":[
                  {"title":"其他网盘","url":"https://pan.baidu.com/s/other","disk_type":"guangya"},
                  {"title":"公开学习资料","unique_id":"source-ref","links":[
                    {"url":"https://www.guangyapan.com/s/public-source?code=AB12",
                     "disk_type":"quark","password":"AB12"}
                  ]}
                ]}}
                """);

        List<DiscoveredResource> results = PanSouSearchResultParser.parseProviders(root, 1, Set.of("GUANGYA"));

        assertEquals(1, results.size());
        DiscoveredResource result = results.get(0);
        assertEquals("GUANGYA", result.getProvider());
        assertEquals("公开学习资料", result.getTitle());
        assertEquals("https://www.guangyapan.com/s/public-source?code=AB12", result.getUrl());
        assertEquals("AB12", result.getCode());
        assertEquals("PANSOU", result.getSource());
        assertEquals("source-ref", result.getSourceRef());
    }

    @Test
    void includesGuangyaInOtherCloudSourcesWithoutChangingQuarkOnlySearch() throws Exception {
        var root = new ObjectMapper().readTree("""
                {"data":{"merged_by_type":{
                  "guangya":[{"url":"HTTPS://WWW.GUANGYAPAN.COM/s/public_source-1?code=AB12#share"}],
                  "baidu":[{"url":"https://pan.baidu.com/s/baidu-source"}],
                  "quark":[{"url":"https://pan.quark.cn/s/quark-source"}]
                }}}
                """);

        List<DiscoveredResource> other = PanSouSearchResultParser.parseOtherClouds(root, 10);
        assertEquals(List.of("GUANGYA", "BAIDU"), other.stream().map(DiscoveredResource::getProvider).toList());
        assertTrue(PanSouSearchResultParser.otherCloudProviders().contains("GUANGYA"));
        assertFalse(PanSouSearchResultParser.otherCloudProviders().contains("QUARK"));
        assertEquals(List.of("QUARK"), PanSouSearchResultParser.parse(root, 10).stream()
                .map(DiscoveredResource::getProvider).toList());
    }

    @Test
    void rejectsGuangyaHostAndSharePathSpoofs() {
        List<String> invalidUrls = List.of(
                "http://www.guangyapan.com/s/source",
                "https://www.guangyapan.com:80/s/source",
                "https://www.guangyapan.com:444/s/source",
                "https://www.guangyapan.com.evil.test/s/source",
                "https://sub.www.guangyapan.com/s/source",
                "https://evil.test/www.guangyapan.com/s/source",
                "https://evil.test/?url=https://www.guangyapan.com/s/source",
                "https://www.guangyapan.com@evil.test/s/source",
                "https://user@www.guangyapan.com/s/source",
                "https://www.guangyapan.com/#/s/source",
                "https://www.guangyapan.com/?share=/s/source",
                "https://www.guangyapan.com/s/",
                "https://www.guangyapan.com/s/source/other",
                "https://www.guangyapan.com/s/../other",
                "https://www.guangyapan.com/s/%2Fsource",
                "https://www.guangyapan.com/s/source?code=AB%0a12",
                "https://www.guangyapan.com/s/source?code=AB%2f12",
                "https://www.guangyapan.com/s/source%zz",
                "https://www.guangyapan.com/s/ source",
                "ftp://www.guangyapan.com/s/source",
                "//www.guangyapan.com/s/source");
        ObjectMapper mapper = new ObjectMapper();
        List<Map<String, String>> entries = new ArrayList<>();
        for (String url : invalidUrls) {
            Map<String, String> entry = Map.of("url", url, "disk_type", "guangya");
            entries.add(entry);
            assertTrue(PanSouSearchResultParser.parseProviders(
                    mapper.valueToTree(Map.of("results", List.of(entry))), 1, Set.of("GUANGYA")).isEmpty(), url);
        }
        String validUrl = "https://www.guangyapan.com/s/real-source/";
        entries.add(Map.of("url", validUrl));
        List<DiscoveredResource> results = PanSouSearchResultParser.parseProviders(
                mapper.valueToTree(Map.of("results", entries)), 1, Set.of("GUANGYA"));
        assertEquals(List.of(validUrl), results.stream().map(DiscoveredResource::getUrl).toList());
    }

    @Test
    void preservesExistingDriveProvidersOnExactHosts() {
        List<Map.Entry<String, String>> sources = List.of(
                Map.entry("https://pan.quark.cn/s/source", "QUARK"),
                Map.entry("https://pan.baidu.com/s/source", "BAIDU"),
                Map.entry("https://www.aliyundrive.com/s/source", "ALIYUN"),
                Map.entry("https://alipan.com/s/source", "ALIYUN"),
                Map.entry("https://www.alipan.com/s/source", "ALIYUN"),
                Map.entry("https://drive.uc.cn/s/source", "UC"),
                Map.entry("https://pan.xunlei.com/s/source", "XUNLEI"),
                Map.entry("https://115.com/s/source", "115"),
                Map.entry("https://www.115.com/s/source", "115"),
                Map.entry("https://123pan.com/s/source", "123PAN"),
                Map.entry("https://www.123pan.com/s/source", "123PAN"),
                Map.entry("https://123684.com/s/source", "123PAN"),
                Map.entry("https://www.123684.com/s/source", "123PAN"),
                Map.entry("https://mypikpak.com/s/source", "PIKPAK"),
                Map.entry("https://toapp.mypikpak.com/s/source", "PIKPAK"),
                Map.entry("https://cloud.189.cn/t/source", "TIANYI"),
                Map.entry("https://h5.cloud.189.cn/share.html", "TIANYI"),
                Map.entry("https://yun.139.com/shareweb/#source", "MOBILE"),
                Map.entry("https://caiyun.139.com/share/source", "MOBILE"));
        var entries = sources.stream().map(source -> Map.of("url", source.getKey())).toList();
        List<DiscoveredResource> results = PanSouSearchResultParser.parseProviders(
                new ObjectMapper().valueToTree(Map.of("list", entries)), 30, Set.of(
                        "QUARK", "BAIDU", "ALIYUN", "UC", "XUNLEI",
                        "115", "123PAN", "PIKPAK", "TIANYI", "MOBILE"));

        assertEquals(sources.stream().map(Map.Entry::getValue).toList(),
                results.stream().map(DiscoveredResource::getProvider).toList());
    }

    @Test
    void rejectsProviderNamesInsideUntrustedUrls() {
        ObjectMapper mapper = new ObjectMapper();
        for (String target : List.of(
                "pan.quark.cn/s/source", "pan.baidu.com/s/source", "www.alipan.com/s/source",
                "drive.uc.cn/s/source", "pan.xunlei.com/s/source", "115.com/s/source",
                "123pan.com/s/source", "mypikpak.com/s/source", "cloud.189.cn/t/source",
                "yun.139.com/share/source")) {
            for (String url : List.of(
                    "https://evil.test/" + target, "https://evil.test/?redirect=https://" + target)) {
                assertTrue(PanSouSearchResultParser.parseProviders(
                        mapper.valueToTree(Map.of("results", List.of(Map.of("url", url)))), 1,
                        Set.of("QUARK", "BAIDU", "ALIYUN", "UC", "XUNLEI",
                                "115", "123PAN", "PIKPAK", "TIANYI", "MOBILE")).isEmpty(), url);
            }
        }
    }

    @Test
    void recognizesPanSouOkAndBadLinkStates() throws Exception {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getPansou().setBaseUrl("http://pansou.test");
        PanSouApiClient apiClient = mock(PanSouApiClient.class);
        PanSouClient client = new PanSouClient(
                new RestTemplateBuilder(), new ObjectMapper(), properties, apiClient);
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate(client));
        server.expect(requestTo("http://pansou.test/api/check/links"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"results":[
                          {"url":"https://pan.quark.cn/s/good","state":"ok"},
                          {"url":"https://pan.quark.cn/s/bad","state":"bad"}
                        ]}
                        """, MediaType.APPLICATION_JSON));

        Map<String, LinkCheckResult> results = client.checkLinks(
                java.util.List.of("https://pan.quark.cn/s/good", "https://pan.quark.cn/s/bad"));

        assertTrue(results.get("https://pan.quark.cn/s/good").checked());
        assertTrue(results.get("https://pan.quark.cn/s/good").valid());
        assertTrue(results.get("https://pan.quark.cn/s/bad").checked());
        assertFalse(results.get("https://pan.quark.cn/s/bad").valid());
        server.verify();
    }

    @Test
    void interleavesLocalAndExternalResults() throws Exception {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getPansou().setBaseUrl("http://pansou.test");
        PanSouApiClient apiClient = mock(PanSouApiClient.class);
        when(apiClient.isConfigured()).thenReturn(true);
        when(apiClient.searchClouds("福尔摩斯", java.util.Set.of("QUARK"), 2)).thenReturn(List.of(resource(
                "外部结果",
                "https://pan.quark.cn/s/external")));
        PanSouClient client = new PanSouClient(
                new RestTemplateBuilder(), new ObjectMapper(), properties, apiClient);
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate(client));
        server.expect(requestTo("http://pansou.test/api/search"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("""
                        {"data":{"results":[
                          {"title":"本地结果","url":"https://pan.quark.cn/s/local"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));

        List<com.gying.movie.dto.DiscoveredResource> results = client.searchQuark("福尔摩斯", 2);

        assertTrue(results.get(0).getUrl().endsWith("/external"));
        assertTrue(results.get(1).getUrl().endsWith("/local"));
        server.verify();
    }

    @Test
    void searchesOnlyAdditionalTelegramChannelsAndKeepsScopedUniqueShares() throws Exception {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getPansou().setBaseUrl("http://pansou.test");
        properties.getPansou().setTelegramFallbackChannels(List.of(" MovieSource ", "MovieSource", "!", "newfilms"));
        PanSouApiClient apiClient = mock(PanSouApiClient.class);
        PanSouClient client = new PanSouClient(
                new RestTemplateBuilder(), new ObjectMapper(), properties, apiClient);
        MockRestServiceServer server = telegramServer(client);
        server.expect(requestTo("http://pansou.test/api/search"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().json("""
                        {"kw":"河谷镇","res":"all","src":"tg","channels":["MovieSource","newfilms"],
                         "cloud_types":["quark"]}
                        """, true))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"results":[
                          {"channel":"MovieSource","unique_id":"MovieSource_42","title":"河谷镇 第一季",
                           "links":[{"url":"https://pan.baidu.com/s/other"},
                                    {"url":"https://pan.quark.cn/s/tg-source"},
                                    {"url":"https://pan.quark.cn/s/tg-source"}]}
                        ]}}
                        """, MediaType.APPLICATION_JSON));

        List<DiscoveredResource> results = client.searchTelegram("河谷镇", Set.of("QUARK"), 5);

        assertEquals(1, results.size());
        assertEquals("PANSOU", results.get(0).getSource());
        assertEquals("QUARK", results.get(0).getProvider());
        assertEquals("TG:MovieSource_42", results.get(0).getSourceRef());
        verifyNoInteractions(apiClient);
        server.verify();
    }

    @Test
    void disabledOrInvalidTelegramChannelListNeverRepeatsDefaultPool() throws Exception {
        ResourceHubProperties properties = new ResourceHubProperties();
        PanSouApiClient apiClient = mock(PanSouApiClient.class);
        PanSouClient client = new PanSouClient(new RestTemplateBuilder(), new ObjectMapper(), properties, apiClient);
        MockRestServiceServer server = telegramServer(client);
        properties.getPansou().setTelegramFallbackChannels(List.of(" ", "not/a/channel"));
        assertTrue(client.searchTelegram("河谷镇", Set.of("QUARK"), 5).isEmpty());
        properties.getPansou().setTelegramFallbackChannels(List.of("MovieSource"));
        assertTrue(client.searchTelegram("河谷镇", Set.of(), 5).isEmpty());
        properties.getPansou().setTelegramFallbackEnabled(false);
        assertTrue(client.searchTelegram("河谷镇", Set.of("QUARK"), 5).isEmpty());
        verifyNoInteractions(apiClient);
        server.verify();
    }

    @Test
    void telegramErrorsAreNotReportedAsAnEmptyResult() throws Exception {
        ResourceHubProperties properties = new ResourceHubProperties();
        properties.getPansou().setBaseUrl("http://pansou.test");
        properties.getPansou().setTelegramFallbackChannels(List.of("MovieSource"));
        PanSouApiClient apiClient = mock(PanSouApiClient.class);
        PanSouClient client = new PanSouClient(new RestTemplateBuilder(), new ObjectMapper(), properties, apiClient);
        MockRestServiceServer server = telegramServer(client);
        server.expect(requestTo("http://pansou.test/api/search"))
                .andRespond(withSuccess("""
                        {"code":503,"data":{}}
                        """, MediaType.APPLICATION_JSON));
        assertThrows(IllegalStateException.class, () -> client.searchTelegram("河谷镇", Set.of("QUARK"), 5));
        verifyNoInteractions(apiClient);
        server.verify();
    }

    private MockRestServiceServer telegramServer(PanSouClient client) throws Exception {
        Field field = PanSouClient.class.getDeclaredField("telegramTemplate");
        field.setAccessible(true);
        return MockRestServiceServer.createServer((RestTemplate) field.get(client));
    }

    private com.gying.movie.dto.DiscoveredResource resource(String title, String url) {
        com.gying.movie.dto.DiscoveredResource resource = new com.gying.movie.dto.DiscoveredResource();
        resource.setTitle(title);
        resource.setUrl(url);
        resource.setProvider("QUARK");
        return resource;
    }

    private RestTemplate restTemplate(PanSouClient client) throws Exception {
        Field field = PanSouClient.class.getDeclaredField("restTemplate");
        field.setAccessible(true);
        return (RestTemplate) field.get(client);
    }
}
