package com.jmj.trade.scheduling;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 각 스케줄 작업이 자기 전용 풀을 이름으로 지정하는지 검증한다. 문자열 리터럴로 지정하므로
 * (모듈 경계 규칙 유지) 오타/누락을 이 테스트로 못 박는다.
 */
class SchedulerRoutingTest {

    @Test
    void monitoringRunsOnItsDedicatedPool() throws Exception {
        assertScheduler("com.jmj.trade.monitoring.MonitoringScheduler", "run", "monitoringTaskScheduler");
    }

    @Test
    void notificationOutboxAndTelegramShareTheNotificationPool() throws Exception {
        assertScheduler("com.jmj.trade.notification.NotificationOutboxScheduler", "sweep",
                "notificationTaskScheduler");
        assertScheduler("com.jmj.trade.notification.TelegramNotificationDeliveryScheduler", "sweep",
                "notificationTaskScheduler");
    }

    @Test
    void monitoringWatchdogRunsOnTheNotificationPool() throws Exception {
        assertScheduler(
                "com.jmj.trade.monitoring.MonitoringHealthWatchdogConfiguration$MonitoringHealthWatchdogTrigger",
                "tick", "notificationTaskScheduler");
    }

    @Test
    void orderOutboxRunsOnItsDedicatedPool() throws Exception {
        assertScheduler("com.jmj.trade.order.OrderOutboxScheduler", "sweep", "orderOutboxTaskScheduler");
    }

    private static void assertScheduler(String className, String methodName, String expectedBean)
            throws Exception {
        Method method = Class.forName(className).getDeclaredMethod(methodName);
        Scheduled scheduled = method.getAnnotation(Scheduled.class);
        assertThat(scheduled)
                .as("%s#%s must be @Scheduled", className, methodName)
                .isNotNull();
        assertThat(scheduled.scheduler())
                .as("%s#%s must route to a dedicated scheduler", className, methodName)
                .isEqualTo(expectedBean);
    }
}
