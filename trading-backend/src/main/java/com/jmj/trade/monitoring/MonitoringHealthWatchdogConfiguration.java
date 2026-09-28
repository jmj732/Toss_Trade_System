package com.jmj.trade.monitoring;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.util.Objects;

/**
 * Registers the watchdog's scheduled trigger, enabled together with the monitoring scheduler via
 * the shared {@code monitoring.scheduler.enabled} property. This is a separate configuration from
 * {@code MonitoringSchedulerConfiguration} on purpose (P0-1 owns it, the scheduler owner owns
 * that one). NOTE (P0-3 dependency): while a single shared scheduler thread exists, a hung cycle
 * blocks this trigger too; a dedicated monitoring executor is required for the watchdog to remain
 * truly independent at runtime.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "monitoring.scheduler", name = "enabled", havingValue = "true")
@EnableScheduling
class MonitoringHealthWatchdogConfiguration {

    @Bean
    MonitoringHealthWatchdogTrigger monitoringHealthWatchdogTrigger(MonitoringHealthWatchdog watchdog) {
        return new MonitoringHealthWatchdogTrigger(watchdog, Clock.systemUTC());
    }

    static final class MonitoringHealthWatchdogTrigger {

        private final MonitoringHealthWatchdog watchdog;
        private final Clock clock;

        MonitoringHealthWatchdogTrigger(MonitoringHealthWatchdog watchdog, Clock clock) {
            this.watchdog = Objects.requireNonNull(watchdog, "watchdog");
            this.clock = Objects.requireNonNull(clock, "clock");
        }

        @Scheduled(fixedDelayString = "${monitoring.health.watchdog-interval:PT5M}",
                initialDelayString = "${monitoring.health.watchdog-initial-delay:PT2M}")
        void tick() {
            watchdog.check(clock.instant());
        }
    }
}
