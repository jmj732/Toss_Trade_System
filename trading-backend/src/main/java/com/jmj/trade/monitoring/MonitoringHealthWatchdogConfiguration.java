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
 * the shared {@code monitoring.scheduler.enabled} property. The trigger runs on the notification
 * pool (two threads, short tasks): on {@code monitoringTaskScheduler} a hung cycle would block the
 * watchdog too, and the single-threaded general pool can be held by long ingestion jobs.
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
                initialDelayString = "${monitoring.health.watchdog-initial-delay:PT2M}",
                scheduler = "notificationTaskScheduler")
        void tick() {
            watchdog.check(clock.instant());
        }
    }
}
