package com.jmj.trade.monitoring;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

final class MonitoringScheduler {

    private static final Logger LOG = LoggerFactory.getLogger(MonitoringScheduler.class);

    private final MonitoringCoordinator coordinator;
    private final MonitoringRunLease lease;
    private final AtomicBoolean running = new AtomicBoolean(false);

    MonitoringScheduler(MonitoringCoordinator coordinator, MonitoringRunLease lease) {
        this.coordinator = Objects.requireNonNull(coordinator, "coordinator");
        this.lease = Objects.requireNonNull(lease, "lease");
    }

    @Scheduled(fixedDelayString = "${monitoring.interval:PT15M}",
            initialDelayString = "${monitoring.initial-delay:PT1M}",
            scheduler = "monitoringTaskScheduler")
    void run() {
        // 프로세스 내 중복 방지: 이전 사이클이 아직 돌고 있으면 DB 왕복 없이 즉시 건너뛴다.
        if (!running.compareAndSet(false, true)) {
            LOG.atWarn()
                    .addKeyValue("operation", "monitoring_scheduler")
                    .addKeyValue("outcome", "skipped_in_progress")
                    .log("monitoring cycle skipped; previous cycle still running");
            return;
        }
        try {
            // 다중 인스턴스 방지: DB 리스를 선점한 인스턴스만 사이클을 돈다.
            var owner = UUID.randomUUID();
            if (!lease.acquire(owner)) {
                LOG.atWarn()
                        .addKeyValue("operation", "monitoring_scheduler")
                        .addKeyValue("outcome", "skipped_lease_held")
                        .log("monitoring cycle skipped; run lease held by another instance");
                return;
            }
            try {
                coordinator.runCycle();
            } finally {
                lease.release(owner);
            }
        } catch (RuntimeException exception) {
            LOG.atWarn()
                    .addKeyValue("operation", "monitoring_scheduler")
                    .addKeyValue("error_type", exception.getClass().getSimpleName())
                    .log("monitoring cycle did not complete");
        } finally {
            running.set(false);
        }
    }
}
