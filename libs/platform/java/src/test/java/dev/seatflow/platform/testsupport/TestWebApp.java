package dev.seatflow.platform.testsupport;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** A web application with only the platform auto-configurations, no database and no Kafka. */
@SpringBootConfiguration
@EnableAutoConfiguration(excludeName = {
    "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
    "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration"
})
@Import(TestWebApp.Endpoints.class)
public class TestWebApp {

    public static final String SECRET_IN_EXCEPTION = "db-password-hunter2";

    @RestController
    public static class Endpoints {
        @GetMapping("/v1/things/{id}")
        Map<String, String> thing(@PathVariable("id") String id) {
            return Map.of(
                    "correlationId", String.valueOf(MDC.get("correlationId")),
                    "traceId", String.valueOf(MDC.get("traceId")));
        }

        @PostMapping("/v1/things")
        Map<String, Object> create(@RequestBody Map<String, Object> body) {
            return body;
        }

        @GetMapping("/v1/boom")
        String boom() {
            throw new IllegalStateException(SECRET_IN_EXCEPTION);
        }

        @GetMapping("/internal/v1/probe")
        Map<String, String> internalProbe() {
            return Map.of("ok", "internal");
        }

        @GetMapping("/internal/v1/booking-only")
        Map<String, String> bookingOnly() {
            return Map.of("ok", "booking");
        }

        @GetMapping("/v1/reports")
        Map<String, String> reports() {
            return Map.of("ok", "reports");
        }

        @GetMapping("/admin/v1/probe")
        Map<String, String> adminProbe() {
            return Map.of("ok", "admin");
        }

        @PostMapping("/v1/provider/webhooks")
        String webhook(@RequestBody String body) {
            return body;
        }

        @PostMapping("/v1/provider/other")
        String other(@RequestBody String body) {
            return body;
        }
    }

    public static ConfigurableApplicationContext start(Class<?>[] extra, String... properties) {
        var sources = new ArrayList<Class<?>>();
        sources.add(TestWebApp.class);
        sources.addAll(List.of(extra));
        var args = new ArrayList<String>();
        args.add("--server.port=0");
        args.add("--logging.structured.format.console=logstash");
        for (String property : properties) {
            args.add("--" + property);
        }
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new)).run(args.toArray(String[]::new));
    }

    public static HttpResponse<String> send(
            ConfigurableApplicationContext app, String method, String path, String body, String... headers) {
        String port = app.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (headers.length > 0) {
            request.headers(headers);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
