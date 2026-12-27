package com.jmj.trade.monitoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Objects;

/**
 * Independent of the monitoring loop: if the loop dies or hangs, no cycle records a heartbeat, and
 * this watchdog is what notices. It is an unconditional bean so tests can drive {@link #check}
 * directly; only the scheduled trigger is gated on {@code monitoring.scheduler.enabled}. It never
 * emits alerts itself — it records the heartbeat source and delegates to the shared alert path.
 */
@Service
class MonitoringHealthWatchdog {

    private static final Logger LOG = LoggerFactory.getLogger(MonitoringHealthWatchdog.class);

    private final MonitoringHealthService health;

    MonitoringHealthWatchdog(MonitoringHealthService health) {
        this.health = Objects.requireNonNull(health, "health");
    }

    void check(Instant now) {
        try {
            health.runWatchdog(now);
        } catch (RuntimeException exception) {
            LOG.atWarn()
                    .addKeyValue("operation", "monitoring_health_watchdog")
                    .addKeyValue("error_type", exception.getClass().getSimpleName())
                    .log("monitoring health watchdog tick did not complete");
        }
    }
}
