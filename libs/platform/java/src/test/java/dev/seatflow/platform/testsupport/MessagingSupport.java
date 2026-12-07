package dev.seatflow.platform.testsupport;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A non-web application with the platform messaging auto-configurations, plus helpers. */
@SpringBootConfiguration
@EnableAutoConfiguration
public class MessagingSupport {

    public static PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:16.4");
    }

    public static KafkaContainer kafka() {
        return new KafkaContainer("apache/kafka:3.8.0");
    }

    public static ConfigurableApplicationContext start(
            PostgreSQLContainer postgres, List<Class<?>> extra, String... properties) {
        var sources = new ArrayList<Class<?>>();
        sources.add(MessagingSupport.class);
        sources.addAll(extra);
        var args = new ArrayList<String>();
        String url = postgres.getJdbcUrl();
        args.add("--spring.datasource.url=" + url + (url.contains("?") ? "&" : "?")
                + "connectTimeout=2&socketTimeout=2");
        args.add("--spring.datasource.username=" + postgres.getUsername());
        args.add("--spring.datasource.password=" + postgres.getPassword());
        args.add("--spring.datasource.hikari.connection-timeout=1000");
        args.add("--spring.datasource.hikari.validation-timeout=500");
        args.add("--seatflow.messaging.producer=booking-service");
        for (String property : properties) {
            args.add("--" + property);
        }
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new))
                .web(WebApplicationType.NONE)
                .run(args.toArray(String[]::new));
    }

    /** Creates the messaging tables from db/messaging.sql, the file each service copies. */
    public static void createSchema(PostgreSQLContainer postgres) {
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        new ResourceDatabasePopulator(new ClassPathResource("db/messaging.sql")).execute(dataSource);
    }

    public static void truncate(JdbcTemplate jdbc) {
        jdbc.execute("TRUNCATE outbox, aggregate_seq, processed_event");
    }

    /** Reads the whole topic from the start until at least {@code atLeast} records arrived or the wait ends. */
    public static List<ConsumerRecord<String, byte[]>> read(
            String bootstrap, String topic, int atLeast, Duration wait) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                ConsumerConfig.GROUP_ID_CONFIG, "reader-" + java.util.UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.METADATA_MAX_AGE_CONFIG, 200);
        var records = new ArrayList<ConsumerRecord<String, byte[]>>();
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + wait.toNanos();
            while (records.size() < atLeast && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
            // One more poll so that unexpected extra records are seen.
            consumer.poll(Duration.ofMillis(500)).forEach(records::add);
        }
        return records;
    }

    public static String header(ConsumerRecord<String, byte[]> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    public static void await(String what, Duration wait, BooleanSupplier condition) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting for " + what);
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
