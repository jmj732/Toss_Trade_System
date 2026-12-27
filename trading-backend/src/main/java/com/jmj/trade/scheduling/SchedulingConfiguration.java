package com.jmj.trade.scheduling;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 스케줄 작업을 전용 스레드 풀로 격리한다(감사 항목 P0-3).
 *
 * <p>과거에는 {@code spring.task.scheduling.pool.size} 설정이 없어 Spring 기본 단일 스레드를 모든
 * {@code @Scheduled} 빈이 공유했다. 그 결과 느린 모니터링 사이클(순차 broker 호출·타임아웃)이 주문
 * outbox 릴레이와 Telegram 전달을 함께 정지시켰다. 여기서 아래 전용 풀을 만들고 각 스케줄러가
 * {@code @Scheduled(scheduler = "...")} 로 자기 풀을 지정한다.
 *
 * <ul>
 *   <li>{@code taskScheduler} — 일반/공유 풀(@Primary). 지정 스케줄러가 없는 작업이 사용한다
 *       (투자 데이터 수집, 시장 이벤트 수집, 시트 동기화, 포트폴리오 갱신, 예측 평가/키 정리).</li>
 *   <li>{@code monitoringTaskScheduler} — 모니터링 사이클 전용. 느린 사이클이 다른 작업을 막지 않는다.</li>
 *   <li>{@code notificationTaskScheduler} — 알림 outbox·Telegram 전달과 모니터링 watchdog처럼 짧은
 *       작업용. Telegram 타임아웃이 모니터링/주문을 막지 않고, 멈춘 모니터링 사이클이 감시를 막지 않는다.</li>
 *   <li>{@code orderOutboxTaskScheduler} — 주문 outbox 릴레이 전용. 주문 처리 지연을 격리한다.</li>
 * </ul>
 *
 * <p>모든 풀은 {@code waitForTasksToCompleteOnShutdown=false} 로 둔다. 실행 중인 작업의 완료는 Spring
 * 생명주기 정지 단계가 기다리고, executor 종료 단계에서 다시 기다리면 정지 단계 뒤에 대기 중인 워커 때문에
 * 제한 시간 전체(30초)를 낭비한다. 처리되지 못한 예외를 로깅 후 삼켜 주기 작업을
 * 살려 두는 공용 오류 핸들러를 쓴다. 풀 타입은 {@code com.jmj.trade} 패키지가 아니므로 빈 인벤토리 골든
 * 테스트에 잡히지 않는다.
 */
@Configuration(proxyBeanMethods = false)
public class SchedulingConfiguration {

    /**
     * 일반 풀 기본 크기는 1이다. 투자 데이터 수집 등 브랜치 이후 추가된 작업은 그동안 단일 스레드에서 차례로
     * 실행됐고, 동시 실행 시 안전성이 아직 확인되지 않았다. 동시성을 검증한 뒤에만 크기를 늘린다.
     */
    @Bean
    @Primary
    ThreadPoolTaskScheduler taskScheduler(
            @Value("${scheduling.pool.general.size:1}") int poolSize,
            @Value("${scheduling.await-termination-seconds:30}") int awaitTerminationSeconds
    ) {
        return scheduler("trade-sched-", poolSize, "general", awaitTerminationSeconds);
    }

    @Bean
    ThreadPoolTaskScheduler monitoringTaskScheduler(
            @Value("${scheduling.pool.monitoring.size:1}") int poolSize,
            @Value("${scheduling.await-termination-seconds:30}") int awaitTerminationSeconds
    ) {
        return scheduler("monitoring-sched-", poolSize, "monitoring", awaitTerminationSeconds);
    }

    @Bean
    ThreadPoolTaskScheduler notificationTaskScheduler(
            @Value("${scheduling.pool.notification.size:2}") int poolSize,
            @Value("${scheduling.await-termination-seconds:30}") int awaitTerminationSeconds
    ) {
        return scheduler("notify-sched-", poolSize, "notification", awaitTerminationSeconds);
    }

    @Bean
    ThreadPoolTaskScheduler orderOutboxTaskScheduler(
            @Value("${scheduling.pool.order-outbox.size:1}") int poolSize,
            @Value("${scheduling.await-termination-seconds:30}") int awaitTerminationSeconds
    ) {
        return scheduler("order-outbox-sched-", poolSize, "order-outbox", awaitTerminationSeconds);
    }

    private static ThreadPoolTaskScheduler scheduler(
            String threadNamePrefix, int poolSize, String pool, int awaitTerminationSeconds) {
        if (poolSize < 1) {
            throw new IllegalArgumentException("scheduler pool size must be at least 1: " + pool);
        }
        if (awaitTerminationSeconds < 1) {
            throw new IllegalArgumentException("await-termination-seconds must be at least 1");
        }
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix(threadNamePrefix);
        scheduler.setWaitForTasksToCompleteOnShutdown(false);
        scheduler.setAwaitTerminationSeconds(awaitTerminationSeconds);
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.setErrorHandler(new SchedulingErrorHandler(pool));
        return scheduler;
    }
}
