package com.jmj.trade.monitoring;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Duration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "monitoring.scheduler", name = "enabled", havingValue = "true")
@EnableScheduling
class MonitoringSchedulerConfiguration {

    @Bean
    MonitoringRunLease monitoringRunLease(
            JdbcTemplate jdbc,
            @Value("${monitoring.scheduler.lease-ttl:PT30M}") Duration leaseTtl
    ) {
        return new MonitoringRunLease(jdbc, leaseTtl);
    }

    @Bean
    MonitoringScheduler monitoringScheduler(MonitoringCoordinator coordinator, MonitoringRunLease lease) {
        return new MonitoringScheduler(coordinator, lease);
    }
}
