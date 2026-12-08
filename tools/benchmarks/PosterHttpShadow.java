package com.gying.movie.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gying.movie.controller.FilePosterController;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

public final class PosterHttpShadow {
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 1 || !arguments[0].matches("[0-9a-f]{12}"))
            throw new IllegalArgumentException("Verification copy run ID is required");
        if (!java.nio.file.Files.readString(Path.of("/poster-copy/.copy-run-id")).equals(arguments[0]))
            throw new IllegalStateException("Verification volume ownership marker does not match");
        var application = new AnnotationConfigWebApplicationContext();
        application.register(ShadowConfiguration.class);
        var factory = new TomcatServletWebServerFactory(8880);
        factory.setBaseDirectory(Path.of("/tmp/tomcat").toFile());
        factory.addConnectorCustomizers(connector -> {
            connector.setProperty("maxThreads", "16");
            connector.setProperty("minSpareThreads", "2");
        });
        var server = factory.getWebServer(servletContext -> {
            application.setServletContext(servletContext);
            application.refresh();
            var dispatcher = servletContext.addServlet("dispatcher", new DispatcherServlet(application));
            dispatcher.setLoadOnStartup(1);
            dispatcher.addMapping("/");
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            application.close();
        }));
        server.start();
        new CountDownLatch(1).await();
    }

    @Configuration
    @EnableWebMvc
    static class ShadowConfiguration {
        @Bean
        ObjectMapper objectMapper() { return new ObjectMapper(); }
        @Bean
        FilePosterStore filePosterStore(ObjectMapper mapper) throws Exception { return new FilePosterStore("/poster-copy/data", mapper); }
        @Bean
        FilePosterController filePosterController(FilePosterStore store) throws Exception { return new FilePosterController(store); }
        @Bean
        ProbeController probeController() { return new ProbeController(); }
    }

    @RestController
    static class ProbeController {
        @GetMapping("/fixture/ready")
        Map<String, Object> ready() { return Map.of("ready", true, "java", System.getProperty("java.version")); }
        @GetMapping("/fixture/metrics")
        Map<String, Object> metrics() {
            return Map.of("heapBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),
                    "maxHeapBytes", Runtime.getRuntime().maxMemory(), "processors", Runtime.getRuntime().availableProcessors(),
                    "gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionCount())).sum(),
                    "gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream().mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum(),
                    "compilationMillis", ManagementFactory.getCompilationMXBean().getTotalCompilationTime(),
                    "epochMillis", System.currentTimeMillis());
        }
    }
}
