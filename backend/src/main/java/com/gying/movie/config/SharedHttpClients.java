package com.gying.movie.config;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;

/**
 * Shares immutable JDK {@link HttpClient} instances across clients with identical transport settings
 * and defers client creation until first outbound request.
 */
@Configuration
public class SharedHttpClients {
    private record ClientKey(long connectTimeoutMillis, HttpClient.Redirect redirect, boolean noProxy) { }

    private static final ConcurrentHashMap<ClientKey, HttpClient> CLIENTS = new ConcurrentHashMap<>();
    private static final ThreadPoolExecutor SHARED_EXECUTOR = createSharedExecutor();

    private static ThreadPoolExecutor createSharedExecutor() {
        AtomicInteger counter = new AtomicInteger(1);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                8,
                8,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                runnable -> {
                    Thread thread = new Thread(runnable, "shared-http-client-" + counter.getAndIncrement());
                    thread.setDaemon(true);
                    return thread;
                });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    static ThreadPoolExecutor sharedExecutor() {
        return SHARED_EXECUTOR;
    }

    public static HttpClient get(Duration connectTimeout, HttpClient.Redirect redirect, boolean noProxy) {
        long connectMillis = connectTimeout == null ? -1L : Math.max(1L, connectTimeout.toMillis());
        HttpClient.Redirect effectiveRedirect = redirect == null ? HttpClient.Redirect.NORMAL : redirect;
        ClientKey key = new ClientKey(connectMillis, effectiveRedirect, noProxy);
        return CLIENTS.computeIfAbsent(key, SharedHttpClients::createClient);
    }

    public static ClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        return requestFactory(connectTimeout, readTimeout, HttpClient.Redirect.NORMAL, false);
    }

    public static ClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout,
            HttpClient.Redirect redirect, boolean noProxy) {
        return new LazyJdkClientHttpRequestFactory(connectTimeout, readTimeout,
                redirect == null ? HttpClient.Redirect.NORMAL : redirect, noProxy);
    }

    @Bean
    public ClientHttpRequestFactoryBuilder<ClientHttpRequestFactory> clientHttpRequestFactoryBuilder() {
        return settings -> {
            ClientHttpRequestFactorySettings effective = settings == null
                    ? ClientHttpRequestFactorySettings.defaults()
                    : settings;
            if (effective.sslBundle() != null) {
                return ClientHttpRequestFactoryBuilder.jdk().build(effective);
            }
            return requestFactory(
                    effective.connectTimeout(),
                    effective.readTimeout(),
                    toJdkRedirect(effective.redirects()),
                    false);
        };
    }

    static HttpClient.Redirect toJdkRedirect(ClientHttpRequestFactorySettings.Redirects redirects) {
        if (redirects == ClientHttpRequestFactorySettings.Redirects.DONT_FOLLOW) {
            return HttpClient.Redirect.NEVER;
        }
        return HttpClient.Redirect.NORMAL;
    }

    private static HttpClient createClient(ClientKey key) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .executor(SHARED_EXECUTOR)
                .followRedirects(key.redirect());
        if (key.connectTimeoutMillis() > 0L) {
            builder.connectTimeout(Duration.ofMillis(key.connectTimeoutMillis()));
        }
        if (key.noProxy()) {
            builder.proxy(HttpClient.Builder.NO_PROXY);
        }
        return builder.build();
    }

    static final class LazyJdkClientHttpRequestFactory implements ClientHttpRequestFactory {
        private final Duration connectTimeout;
        private final Duration readTimeout;
        private final HttpClient.Redirect redirect;
        private final boolean noProxy;
        private volatile JdkClientHttpRequestFactory delegate;

        LazyJdkClientHttpRequestFactory(Duration connectTimeout, Duration readTimeout,
                HttpClient.Redirect redirect, boolean noProxy) {
            this.connectTimeout = connectTimeout;
            this.readTimeout = readTimeout;
            this.redirect = redirect;
            this.noProxy = noProxy;
        }

        Duration connectTimeout() {
            return connectTimeout;
        }

        Duration readTimeout() {
            return readTimeout;
        }

        HttpClient.Redirect redirect() {
            return redirect;
        }

        boolean noProxy() {
            return noProxy;
        }

        boolean isInitialized() {
            return delegate != null;
        }

        JdkClientHttpRequestFactory resolveDelegate() {
            JdkClientHttpRequestFactory existing = delegate;
            if (existing != null) return existing;
            synchronized (this) {
                existing = delegate;
                if (existing != null) return existing;
                JdkClientHttpRequestFactory created = new JdkClientHttpRequestFactory(
                        get(connectTimeout, redirect, noProxy));
                if (readTimeout != null) {
                    created.setReadTimeout(readTimeout);
                }
                delegate = created;
                return created;
            }
        }

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod httpMethod) throws IOException {
            return resolveDelegate().createRequest(uri, httpMethod);
        }
    }
}
