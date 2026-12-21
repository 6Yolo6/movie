package com.gying.movie.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

class SharedHttpClientsTest {

    @Test
    void sharesIdenticalConfigsAndSeparatesDistinctConfigs() {
        HttpClient first = SharedHttpClients.get(Duration.ofSeconds(15), HttpClient.Redirect.NEVER, false);
        HttpClient second = SharedHttpClients.get(Duration.ofSeconds(15), HttpClient.Redirect.NEVER, false);
        HttpClient withNoProxy = SharedHttpClients.get(Duration.ofSeconds(15), HttpClient.Redirect.NEVER, true);
        HttpClient withNormalRedirect = SharedHttpClients.get(Duration.ofSeconds(15), HttpClient.Redirect.NORMAL, false);
        HttpClient withOtherTimeout = SharedHttpClients.get(Duration.ofSeconds(5), HttpClient.Redirect.NEVER, false);

        assertSame(first, second);
        assertNotSame(first, withNoProxy);
        assertNotSame(first, withNormalRedirect);
        assertNotSame(first, withOtherTimeout);
        assertSame(SharedHttpClients.sharedExecutor(), first.executor().orElseThrow());
        assertSame(SharedHttpClients.sharedExecutor(), withNoProxy.executor().orElseThrow());
        assertTrue(SharedHttpClients.sharedExecutor().allowsCoreThreadTimeOut());
        assertEquals(8, SharedHttpClients.sharedExecutor().getMaximumPoolSize());
    }

    @Test
    void requestFactoryIsLazyAndPreservesDistinctReadTimeouts() {
        ClientHttpRequestFactory first = SharedHttpClients.requestFactory(Duration.ofSeconds(5), Duration.ofSeconds(8));
        ClientHttpRequestFactory second = SharedHttpClients.requestFactory(Duration.ofSeconds(5), Duration.ofSeconds(30));

        var lazyFirst = (SharedHttpClients.LazyJdkClientHttpRequestFactory) first;
        var lazySecond = (SharedHttpClients.LazyJdkClientHttpRequestFactory) second;

        assertFalse(lazyFirst.isInitialized());
        assertFalse(lazySecond.isInitialized());
        assertEquals(Duration.ofSeconds(8), lazyFirst.readTimeout());
        assertEquals(Duration.ofSeconds(30), lazySecond.readTimeout());

        JdkClientHttpRequestFactory resolvedFirst = lazyFirst.resolveDelegate();
        JdkClientHttpRequestFactory resolvedSecond = lazySecond.resolveDelegate();
        assertTrue(lazyFirst.isInitialized());
        assertTrue(lazySecond.isInitialized());
        assertNotSame(resolvedFirst, resolvedSecond);
    }

    @Test
    void springBuilderMapsRedirectsAndTimeouts() {
        ClientHttpRequestFactoryBuilder<ClientHttpRequestFactory> builder =
                new SharedHttpClients().clientHttpRequestFactoryBuilder();
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(3))
                .withReadTimeout(Duration.ofSeconds(12))
                .withRedirects(ClientHttpRequestFactorySettings.Redirects.DONT_FOLLOW);

        var factory = (SharedHttpClients.LazyJdkClientHttpRequestFactory) builder.build(settings);
        assertFalse(factory.isInitialized());
        assertEquals(Duration.ofSeconds(3), factory.connectTimeout());
        assertEquals(Duration.ofSeconds(12), factory.readTimeout());
        assertEquals(HttpClient.Redirect.NEVER, factory.redirect());
        assertFalse(factory.noProxy());
    }
}
