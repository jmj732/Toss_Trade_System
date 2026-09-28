package com.jmj.trade.scheduling;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P0-3 핵심 회귀 방지: 한 풀에서 오래 걸리는(블록된) 작업이 다른 풀의 주기 작업을 멈추지 않는다.
 *
 * <p>실제 {@code @Scheduled(scheduler = ...)} 라우팅을 통해 검증한다. 모니터링 전용 풀을 래치로
 * 붙잡아 두고, 그 동안 주문 outbox 전용 풀의 틱이 계속 도는지 확인한다. 두 풀이 스레드 이름
 * 접두사로 구분되는 것까지 함께 못 박는다.
 */
@SpringBootTest(classes = TradingBackendApplication.class)
@Import(SchedulerPoolIsolationTest.IsolationTasks.class)
class SchedulerPoolIsolationTest extends PostgresIntegrationTest {

    @AfterAll
    static void unblock() {
        IsolationTasks.RELEASE.countDown();
    }

    @Test
    void aBlockedMonitoringTaskDoesNotStallTheOrderOutboxPool() throws Exception {
        assertThat(IsolationTasks.MONITORING_STARTED.await(5, TimeUnit.SECONDS))
                .as("monitoring pool task should start")
                .isTrue();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (IsolationTasks.ORDER_TICKS.get() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }

        assertThat(IsolationTasks.ORDER_TICKS.get())
                .as("order-outbox pool keeps ticking while monitoring is blocked")
                .isGreaterThanOrEqualTo(3);
        assertThat(IsolationTasks.orderThreadName).startsWith("order-outbox-sched-");
        assertThat(IsolationTasks.monitoringThreadName).startsWith("monitoring-sched-");
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableScheduling
    static class IsolationTasks {

        static final CountDownLatch MONITORING_STARTED = new CountDownLatch(1);
        static final CountDownLatch RELEASE = new CountDownLatch(1);
        static final AtomicInteger ORDER_TICKS = new AtomicInteger();
        static volatile String monitoringThreadName;
        static volatile String orderThreadName;

        @Scheduled(initialDelay = 0, fixedDelay = 60_000, scheduler = "monitoringTaskScheduler")
        void blockMonitoringPool() throws InterruptedException {
            monitoringThreadName = Thread.currentThread().getName();
            MONITORING_STARTED.countDown();
            RELEASE.await(10, TimeUnit.SECONDS);
        }

        @Scheduled(initialDelay = 0, fixedDelay = 50, scheduler = "orderOutboxTaskScheduler")
        void tickOrderPool() {
            orderThreadName = Thread.currentThread().getName();
            ORDER_TICKS.incrementAndGet();
        }
    }
}
