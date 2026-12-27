package com.jmj.trade.monitoring;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = TradingBackendApplication.class)
class MonitoringHealthServiceIntegrationTest extends PostgresIntegrationTest {

    private static final UUID USER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final Instant T0 = Instant.parse("2026-09-28T00:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MonitoringHealthService health;

    @Autowired
    private MonitoringHealthWatchdog watchdog;

    @BeforeEach
    void reset() {
        jdbc.execute("""
                TRUNCATE monitoring_health_sources, monitoring_health_status, monitoring_health_heartbeats,
                    notification_outbox_events, telegram_notification_deliveries, monitoring_watchlist,
                    monitoring_current_states, monitoring_state_history, users CASCADE
                """);
        jdbc.update("INSERT INTO users (id) VALUES (?)", USER_ID);
    }

    @Test
    void worseningAlertsOnceThenDedupsAndFinallyRecovers() {
        health.publishCycle(List.of(failed(MonitoringHealth.SOURCE_EVALUATOR, MonitoringHealthState.FAILED)),
                T0, T0, false, Set.of(USER_ID));
        health.publishCycle(List.of(failed(MonitoringHealth.SOURCE_EVALUATOR, MonitoringHealthState.FAILED)),
                T0.plus(1, ChronoUnit.MINUTES), T0.plus(1, ChronoUnit.MINUTES), false, Set.of(USER_ID));

        assertThat(alertCount("FAILED")).isEqualTo(1);

        health.publishCycle(List.of(healthy(MonitoringHealth.SOURCE_EVALUATOR)),
                T0.plus(2, ChronoUnit.MINUTES), T0.plus(2, ChronoUnit.MINUTES), false, Set.of(USER_ID));

        assertThat(alertCount("HEALTHY")).isEqualTo(1);
        assertThat(overallState()).isEqualTo("HEALTHY");
    }

    @Test
    void staleFredSummaryIsPlainKoreanWhileMachineFieldsStayUnchanged() {
        health.publishCycle(List.of(failed(MonitoringHealth.SOURCE_FRED, MonitoringHealthState.STALE)),
                T0, T0, false, Set.of(USER_ID));

        var alert = jdbc.queryForMap("""
                SELECT payload->>'scope' AS scope, payload->>'subjectKey' AS subject_key,
                       payload->>'newState' AS new_state, payload->'evidence'->>'summary' AS summary
                  FROM notification_outbox_events WHERE event_type = 'MONITORING_ALERT'
                """);
        assertThat(alert).containsEntry("scope", "SYSTEM")
                .containsEntry("subject_key", "SYSTEM_HEALTH")
                .containsEntry("new_state", "STALE")
                .containsEntry("summary", "모니터링 이상: 거시경제 자료(FRED)가 오래됨");
    }

    @Test
    void flappingWithinCooldownEmitsAtMostOneWorseAlert() {
        // SOURCE_BROKER_QUOTES is a coordinator-observed source; publishCycle does not recompute it,
        // so the passed observation drives the overall state (unlike SEC/TELEGRAM/HEARTBEAT).
        health.publishCycle(List.of(failed(MonitoringHealth.SOURCE_BROKER_QUOTES, MonitoringHealthState.DEGRADED)),
                T0, T0, false, Set.of(USER_ID));
        health.publishCycle(List.of(healthy(MonitoringHealth.SOURCE_BROKER_QUOTES)),
                T0.plus(5, ChronoUnit.MINUTES), T0.plus(5, ChronoUnit.MINUTES), false, Set.of(USER_ID));
        health.publishCycle(List.of(failed(MonitoringHealth.SOURCE_BROKER_QUOTES, MonitoringHealthState.DEGRADED)),
                T0.plus(10, ChronoUnit.MINUTES), T0.plus(10, ChronoUnit.MINUTES), false, Set.of(USER_ID));
        health.publishCycle(List.of(healthy(MonitoringHealth.SOURCE_BROKER_QUOTES)),
                T0.plus(15, ChronoUnit.MINUTES), T0.plus(15, ChronoUnit.MINUTES), false, Set.of(USER_ID));

        assertThat(alertCount("DEGRADED")).isEqualTo(1);
    }

    @Test
    void watchdogRaisesHeartbeatAlertOnceWhenLoopStops() {
        seedWatchlist();
        var farFuture = Instant.now().plus(6, ChronoUnit.HOURS);

        watchdog.check(farFuture);
        watchdog.check(farFuture.plus(10, ChronoUnit.MINUTES));

        assertThat(overallState()).isIn("STALE", "FAILED");
        assertThat(totalAlerts()).isEqualTo(1);
        var heartbeat = jdbc.queryForObject("""
                SELECT state FROM monitoring_health_sources WHERE source_key = ?
                """, String.class, MonitoringHealth.SOURCE_HEARTBEAT);
        assertThat(heartbeat).isIn("STALE", "FAILED");
    }

    private void seedWatchlist() {
        jdbc.update("""
                INSERT INTO monitoring_watchlist (id, user_id, symbol, status, levels, evidence,
                    observed_at, created_at, updated_at)
                VALUES (?, ?, 'AAPL', 'WATCH',
                    '{"prepare":1,"confirm":2,"pullback":3,"invalidate":4}'::jsonb, '{}'::jsonb,
                    now(), now(), now())
                """, UUID.randomUUID(), USER_ID);
    }

    private MonitoringHealth.SourceObservation failed(String key, MonitoringHealthState state) {
        return MonitoringHealth.SourceObservation.failed(key, state, "TEST", "test degradation");
    }

    private MonitoringHealth.SourceObservation healthy(String key) {
        return MonitoringHealth.SourceObservation.healthy(key, T0, T0);
    }

    private int alertCount(String newState) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM notification_outbox_events
                 WHERE event_type = 'MONITORING_ALERT' AND payload->>'newState' = ?
                """, Integer.class, newState);
    }

    private int totalAlerts() {
        return jdbc.queryForObject("""
                SELECT count(*) FROM notification_outbox_events WHERE event_type = 'MONITORING_ALERT'
                """, Integer.class);
    }

    private String overallState() {
        return jdbc.queryForObject("SELECT state FROM monitoring_health_status WHERE subject_key = ?",
                String.class, MonitoringHealth.SUBJECT_KEY);
    }
}
