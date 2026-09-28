package com.jmj.trade.scheduling;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.ErrorHandler;

import java.util.Objects;

/**
 * 스케줄러 스레드에서 처리되지 못한 예외가 주기 작업을 죽이지 않도록 로깅 후 삼키는 핸들러.
 *
 * <p>기본 {@code ThreadPoolTaskScheduler} 는 핸들러 미지정 시 반복 작업의 예외를 로깅 후 삼기지만,
 * 이 프로젝트의 다른 스케줄러가 쓰는 구조화 로깅 형식({@code LOG.atWarn().addKeyValue(...)})으로
 * 신호를 남기기 위해 명시적으로 설정한다. {@code handleError} 는 절대 다시 던지지 않으므로 주기
 * 작업의 다음 실행이 계속 예약된다.
 */
final class SchedulingErrorHandler implements ErrorHandler {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulingErrorHandler.class);

    private final String pool;

    SchedulingErrorHandler(String pool) {
        this.pool = Objects.requireNonNull(pool, "pool");
    }

    @Override
    public void handleError(Throwable throwable) {
        LOG.atWarn()
                .addKeyValue("operation", "scheduler_task")
                .addKeyValue("pool", pool)
                .addKeyValue("error_type", throwable.getClass().getSimpleName())
                .log("scheduled task raised an unhandled error; task remains scheduled");
    }
}
