package com.jmj.trade.scheduling;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchedulingConfigurationTest {

    private final SchedulingConfiguration configuration = new SchedulingConfiguration();
    private static final int AWAIT = 30;

    @Test
    void defaultGeneralPoolHasOneThread() {
        new ApplicationContextRunner()
                .withUserConfiguration(SchedulingConfiguration.class)
                .run(context -> {
                    var general = context.getBean(ThreadPoolTaskScheduler.class);
                    assertThat(general.getThreadNamePrefix()).isEqualTo("trade-sched-");
                    assertThat(general.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(1);
                });
    }

    @Test
    void dedicatedPoolsHaveDistinctThreadPrefixesAndSizes() {
        var general = initialize(configuration.taskScheduler(1, AWAIT), "trade-sched-", 1);
        var monitoring = initialize(configuration.monitoringTaskScheduler(1, AWAIT), "monitoring-sched-", 1);
        var notification = initialize(configuration.notificationTaskScheduler(2, AWAIT), "notify-sched-", 2);
        var order = initialize(configuration.orderOutboxTaskScheduler(1, AWAIT), "order-outbox-sched-", 1);

        assertThat(general.getThreadNamePrefix()).isNotEqualTo(monitoring.getThreadNamePrefix());
        assertThat(monitoring.getThreadNamePrefix()).isNotEqualTo(order.getThreadNamePrefix());
        assertThat(notification.getThreadNamePrefix()).isEqualTo("notify-sched-");
    }

    @Test
    void rejectsANonPositivePoolSize() {
        assertThatThrownBy(() -> configuration.monitoringTaskScheduler(0, AWAIT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsANonPositiveAwaitTermination() {
        assertThatThrownBy(() -> configuration.taskScheduler(1, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ThreadPoolTaskScheduler initialize(
            ThreadPoolTaskScheduler scheduler, String expectedPrefix, int expectedSize) {
        scheduler.initialize();
        try {
            assertThat(scheduler.getThreadNamePrefix()).isEqualTo(expectedPrefix);
            assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(expectedSize);
            return scheduler;
        } finally {
            scheduler.shutdown();
        }
    }
}
