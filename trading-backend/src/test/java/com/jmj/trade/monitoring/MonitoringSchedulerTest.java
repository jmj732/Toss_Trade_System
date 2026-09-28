package com.jmj.trade.monitoring;

import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MonitoringSchedulerTest {

    @Test
    void skipsTheCycleWhenTheLeaseIsHeldElsewhere() {
        var coordinator = mock(MonitoringCoordinator.class);
        var lease = mock(MonitoringRunLease.class);
        when(lease.acquire(any())).thenReturn(false);
        var scheduler = new MonitoringScheduler(coordinator, lease);

        scheduler.run();

        verifyNoInteractions(coordinator);
        verify(lease, never()).release(any());
    }

    @Test
    void acquiresRunsAndReleasesInOrderOnTheHappyPath() {
        var coordinator = mock(MonitoringCoordinator.class);
        var lease = mock(MonitoringRunLease.class);
        when(lease.acquire(any())).thenReturn(true);
        var scheduler = new MonitoringScheduler(coordinator, lease);

        scheduler.run();

        var order = inOrder(lease, coordinator);
        order.verify(lease).acquire(any(UUID.class));
        order.verify(coordinator).runCycle();
        order.verify(lease).release(any(UUID.class));
    }

    @Test
    void releasesTheLeaseAndRecoversWhenTheCycleThrows() {
        var coordinator = mock(MonitoringCoordinator.class);
        var lease = mock(MonitoringRunLease.class);
        when(lease.acquire(any())).thenReturn(true);
        doThrow(new IllegalStateException("cycle failed")).when(coordinator).runCycle();
        var scheduler = new MonitoringScheduler(coordinator, lease);

        // 예외를 던져도 삼켜지고 리스는 반납되며, in-process 가드가 복구되어 다음 틱이 다시 돈다.
        scheduler.run();
        scheduler.run();

        verify(coordinator, times(2)).runCycle();
        verify(lease, times(2)).release(any(UUID.class));
    }

    @Test
    void inProcessGuardPreventsAnOverlappingCycle() throws Exception {
        var lease = mock(MonitoringRunLease.class);
        when(lease.acquire(any())).thenReturn(true);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cycles = new AtomicInteger();
        var coordinator = mock(MonitoringCoordinator.class);
        // 첫 호출은 사이클 안에서 블록시켜 겹치는 두 번째 호출이 즉시 건너뛰는지 확인한다.
        org.mockito.Mockito.doAnswer(invocation -> {
            cycles.incrementAndGet();
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(coordinator).runCycle();

        var scheduler = new MonitoringScheduler(coordinator, lease);
        var blocking = new Thread(scheduler::run, "monitoring-blocking");
        blocking.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        scheduler.run(); // overlapping invocation on the test thread

        verify(lease, times(1)).acquire(any());
        assertThat(cycles.get()).isEqualTo(1);

        release.countDown();
        blocking.join(5_000);
        verify(coordinator, times(1)).runCycle();
    }
}
