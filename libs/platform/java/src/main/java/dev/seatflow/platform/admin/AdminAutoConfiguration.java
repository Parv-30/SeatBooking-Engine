package dev.seatflow.platform.admin;

import dev.seatflow.platform.outbox.OutboxAutoConfiguration;
import dev.seatflow.platform.outbox.OutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/** The admin guard and the denial auditor, for a service that has an outbox; a warning for one without. */
@AutoConfiguration(after = OutboxAutoConfiguration.class)
public class AdminAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(AdminAutoConfiguration.class);

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(OutboxWriter.class)
    static class WithOutbox {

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

    /** No outbox, no audit: say so at startup instead of silently answering 403 without a record. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(OutboxWriter.class)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    static class WithoutOutbox {

        @Bean
        SmartInitializingSingleton adminAuditDisabledWarning() {
            return () -> LOG.atWarn().log("no OutboxWriter bean: refused and failed /admin/** requests are "
                    + "NOT audited (AdminDeniedAuditor and AdminGuard are not registered)");
        }
    }
}
