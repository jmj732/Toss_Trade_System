package com.jmj.trade.monitoring;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

/** A stuck monitoring cycle must not stop the watchdog that is supposed to report it. */
@SpringBootTest(classes = TradingBackendApplication.class, properties = {
        "monitoring.scheduler.enabled=true",
        "monitoring.initial-delay=PT1H",
        "monitoring.health.watchdog-initial-delay=PT2S",
        "monitoring.health.watchdog-interval=PT0.05S"
})
@Import(MonitoringWatchdogSchedulingIntegrationTest.StuckMonitoringTask.class)
@DirtiesContext
class MonitoringWatchdogSchedulingIntegrationTest extends PostgresIntegrationTest {

    @MockitoBean
    private MonitoringHealthWatchdog watchdog;

    @AfterAll
    static void unblock() {
        StuckMonitoringTask.RELEASE.countDown();
    }

    @Test
    void watchdogKeepsTickingWhileTheMonitoringPoolIsBlocked() throws Exception {
        assertThat(StuckMonitoringTask.STARTED.await(5, TimeUnit.SECONDS)).isTrue();
        var ticks = new CountDownLatch(3);
        var thread = new String[1];
        doAnswer(invocation -> {
            thread[0] = Thread.currentThread().getName();
            ticks.countDown();
            return null;
        }).when(watchdog).check(any());

        assertThat(ticks.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(thread[0]).startsWith("notify-sched-");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StuckMonitoringTask {

        static final CountDownLatch STARTED = new CountDownLatch(1);
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @Scheduled(initialDelay = 0, fixedDelay = 60_000, scheduler = "monitoringTaskScheduler")
        void block() throws InterruptedException {
            STARTED.countDown();
            RELEASE.await(20, TimeUnit.SECONDS);
        }
    }
}
