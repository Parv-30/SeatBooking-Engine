package dev.seatflow.platform.inbox;

import dev.seatflow.platform.outbox.ReliableProducers;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaConsumerFactoryCustomizer;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Inbox and listener defaults ({@code auto.offset.reset=earliest} unless the service sets it). Listeners receive {@code ConsumerRecord<String, byte[]>}, so a
 * dead-lettered record keeps its original bytes. Retry timing:
 * {@code seatflow.inbox.retry.{initial-interval, max-interval, impossible-interval}}.
 */
@AutoConfiguration(afterName = {
    "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
    "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
    "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
    "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration"
})
public class InboxAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnSingleCandidate(DataSource.class)
    static class Guard {
        @Bean
        @ConditionalOnMissingBean
        InboxGuard inboxGuard(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
            return new InboxGuard(jdbc, transactions);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(KafkaProperties.class)
    static class Listeners {

        @Bean
        DefaultKafkaConsumerFactoryCustomizer platformConsumerDefaults() {
            return factory -> {
                bytes(factory);
                Map<String, Object> defaults = new HashMap<>();
                // Offsets are committed by the container only, after the record was handled.
                defaults.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
                // Kafka's "latest" would silently skip what was published before a group's first commit.
                if (!factory.getConfigurationProperties().containsKey(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG)) {
                    defaults.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
                }
                factory.updateConfigs(defaults);
            };
        }

        @SuppressWarnings("unchecked")
        private static void bytes(DefaultKafkaConsumerFactory<?, ?> factory) {
            ((DefaultKafkaConsumerFactory<Object, byte[]>) factory).setValueDeserializer(new ByteArrayDeserializer());
        }

        @Bean
        @ConditionalOnMissingBean(RecordInterceptor.class)
        RecordInterceptor<Object, Object> correlationRecordInterceptor() {
            return new CorrelationRecordInterceptor();
        }

        @Bean
        @ConditionalOnMissingBean(CommonErrorHandler.class)
        DeadLetterPublisher deadLetterPublisher(KafkaProperties kafka) {
            return new DeadLetterPublisher(kafka);
        }

        @Bean
        @ConditionalOnMissingBean(CommonErrorHandler.class)
        CommonErrorHandler consumerErrorHandler(DeadLetterPublisher deadLetters, Environment environment) {
            return ConsumerErrorHandling.errorHandler(deadLetters.template,
                    duration(environment, "initial-interval", Duration.ofMillis(500)),
                    duration(environment, "max-interval", Duration.ofSeconds(30)),
                    duration(environment, "impossible-interval", Duration.ofSeconds(1)));
        }

        private static Duration duration(Environment environment, String name, Duration fallback) {
            return Binder.get(environment).bind("seatflow.inbox.retry." + name, Duration.class).orElse(fallback);
        }
    }

    /**
     * Owns the dead-letter producer. It deliberately exposes no ProducerFactory or KafkaTemplate
     * bean, which would replace Boot's.
     */
    static class DeadLetterPublisher implements DisposableBean {

        private final DefaultKafkaProducerFactory<String, byte[]> factory;
        final KafkaTemplate<String, byte[]> template;

        DeadLetterPublisher(KafkaProperties kafka) {
            factory = new DefaultKafkaProducerFactory<>(ReliableProducers.config(kafka.buildProducerProperties()));
            template = new KafkaTemplate<>(factory);
            // The default listener logs the whole record, payload included, when a send fails.
            template.setProducerListener(new ProducerListener<>() {});
        }

        @Override
        public void destroy() {
            factory.destroy();
        }
    }
}
