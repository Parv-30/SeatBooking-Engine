package dev.seatflow.platform.admin;

import dev.seatflow.platform.outbox.OutboxWriter;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;

/** The admin guard and the denial auditor, for a service that has an outbox. */
@AutoConfiguration(after = dev.seatflow.platform.outbox.OutboxAutoConfiguration.class)
@ConditionalOnBean(OutboxWriter.class)
public class AdminAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    AdminAudit adminAudit(OutboxWriter outbox, PlatformTransactionManager transactions) {
        return new AdminAudit(outbox, transactions);
    }

    @Bean
    @ConditionalOnMissingBean
    AdminGuard adminGuard(AdminAudit audit) {
        return new AdminGuard(audit);
    }

    @Bean
    @ConditionalOnMissingBean
    AdminDeniedAuditor adminDeniedAuditor(AdminAudit audit) {
        return new AdminDeniedAuditor(audit);
    }
}
