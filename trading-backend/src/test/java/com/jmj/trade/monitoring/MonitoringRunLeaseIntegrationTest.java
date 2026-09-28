package com.jmj.trade.monitoring;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V49 로 만든 {@code monitoring_run_leases} 위의 리스 의미를 검증한다. 기본 프로파일과 동일한
 * {@code @SpringBootTest} 형태라 기존 컨텍스트를 재사용한다(새 캐시 컨텍스트를 만들지 않음).
 */
@SpringBootTest(classes = TradingBackendApplication.class)
class MonitoringRunLeaseIntegrationTest extends PostgresIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM monitoring_run_leases");
    }

    @Test
    void aHeldLeaseBlocksOtherOwnersUntilReleased() {
        var lease = new MonitoringRunLease(jdbc, Duration.ofMinutes(30));
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();

        assertThat(lease.acquire(first)).isTrue();
        assertThat(lease.acquire(second)).as("second owner blocked while lease valid").isFalse();
        assertThat(lease.renew(first)).isTrue();
        assertThat(lease.renew(second)).as("non-owner cannot renew").isFalse();

        lease.release(first);

        assertThat(lease.acquire(second)).as("released lease can be re-acquired").isTrue();
    }

    @Test
    void anExpiredLeaseCanBeStolen() {
        var expired = new MonitoringRunLease(jdbc, Duration.ofMillis(1));
        var owner = UUID.randomUUID();
        assertThat(expired.acquire(owner)).isTrue();
        // 만료를 강제로 과거로 당긴다(sleep 없이 결정적으로). 창(acquired < expires) 제약을
        // 지키기 위해 acquired_at 도 함께 과거로 옮긴다.
        jdbc.update("UPDATE monitoring_run_leases SET acquired_at = CURRENT_TIMESTAMP - INTERVAL '2 second', "
                + "expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'");

        var challenger = new MonitoringRunLease(jdbc, Duration.ofMinutes(30));
        assertThat(challenger.acquire(UUID.randomUUID())).as("expired lease is stealable").isTrue();
    }
}
