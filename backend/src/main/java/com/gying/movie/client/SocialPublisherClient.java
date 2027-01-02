package com.gying.movie.client;

import com.gying.movie.dto.ShareCheck;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class SocialPublisherClient {
    private final RestClient restClient;
    private final RestClient healthClient;
    private final String token;

    public SocialPublisherClient(
            @Value("${social-publisher.base-url:${SOCIAL_PUBLISHER_BASE_URL:http://social-publisher:8093}}") String baseUrl,
            @Value("${social-publisher.token:${SOCIAL_PUBLISHER_TOKEN:${APP_INTERNAL_TOKEN:}}}") String token) {
        this.restClient = RestClient.builder().baseUrl(baseUrl).build();
        this.healthClient = RestClient.builder().baseUrl(baseUrl)
                .requestFactory(com.gying.movie.config.SharedHttpClients.requestFactory(
                        java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(30),
                        java.net.http.HttpClient.Redirect.NEVER, false)).build();
        this.token = token == null ? "" : token.trim();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> publish(Long logId) {
        if (token.isBlank()) {
            throw new IllegalStateException("Social publisher token is not configured");
        }
        Map<String, Object> response = restClient.post()
                .uri("/posts/{id}", logId)
                .header("X-Internal-Token", token)
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> publishDaily(Long logId, String forum) {
        Map<String, Object> result = restClient.post().uri("/posts/{id}", logId)
                .header("X-Internal-Token", requiredToken()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(forum == null ? Map.of("dailySync", true) : Map.of("dailySync", true, "confirmedForum", forum))
                .retrieve().body(Map.class);
        return result == null ? Map.of() : result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> publishOwnedWeibo(Long logId) {
        Map<String, Object> result = restClient.post().uri("/posts/{id}", logId)
                .header("X-Internal-Token", requiredToken()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(Map.of("confirmedOwnedWeibo", true)).retrieve().body(Map.class);
        return result == null ? Map.of() : result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> publishReviewedTieba(Long logId, Map<String, Object> review) {
        Map<String, Object> result = restClient.post().uri("/posts/{id}/reviewed-tieba", logId)
                .header("X-Internal-Token", requiredToken()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(review).retrieve().body(Map.class);
        return result == null ? Map.of() : result;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> publishTieba(Long logId, String forum) {
        Map<String, Object> result = restClient.post().uri("/posts/{id}", logId)
                .header("X-Internal-Token", requiredToken()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(Map.of("confirmedForum", forum)).retrieve().body(Map.class);
        return result == null ? Map.of() : result;
    }

    public ShareCheck checkShare(Long resourceId) {
        return healthClient.post().uri("/resources/{id}/check-share", resourceId)
                .header("X-Internal-Token", requiredToken())
                .retrieve().body(ShareCheck.class);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> health() {
        Map<String, Object> response = healthClient.get().uri("/health")
                .header("X-Internal-Token", requiredToken()).retrieve().body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> qqAccounts() {
        Map<String, Object> response = restClient.get()
                .uri("/accounts/qq")
                .header("X-Internal-Token", requiredToken())
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> startQqLogin(Map<String, Object> request) {
        Map<String, Object> response = restClient.post()
                .uri("/accounts/qq/login")
                .header("X-Internal-Token", requiredToken())
                .body(request)
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> qqLoginStatus(String accountKey) {
        Map<String, Object> response = restClient.get()
                .uri("/accounts/qq/{accountKey}/login-status", accountKey)
                .header("X-Internal-Token", requiredToken())
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> removeQqAccount(String accountKey) {
        Map<String, Object> response = restClient.delete()
                .uri("/accounts/qq/{accountKey}", accountKey)
                .header("X-Internal-Token", requiredToken())
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> startWeiboLogin() {
        Map<String, Object> response = restClient.post()
                .uri("/accounts/weibo/login")
                .header("X-Internal-Token", requiredToken())
                .body(Map.of())
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> weiboLoginStatus() {
        Map<String, Object> response = restClient.get()
                .uri("/accounts/weibo/login-status")
                .header("X-Internal-Token", requiredToken())
                .retrieve()
                .body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> weiboSessionStatus() {
        Map<String, Object> response = restClient.get()
                .uri("/accounts/weibo/session-status")
                .header("X-Internal-Token", requiredToken())
                .retrieve().body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> startTiebaLogin() {
        Map<String, Object> response = restClient.post().uri("/accounts/tieba/login")
                .header("X-Internal-Token", requiredToken())
                .body(Map.of()).retrieve().body(Map.class);
        return response == null ? Map.of() : response;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> tiebaLoginStatus() {
        Map<String, Object> response = restClient.get().uri("/accounts/tieba/login-status")
                .header("X-Internal-Token", requiredToken()).retrieve().body(Map.class);
        return response == null ? Map.of() : response;
    }

    private String requiredToken() {
        if (token.isBlank()) {
            throw new IllegalStateException("Social publisher token is not configured");
        }
        return token;
    }
}
