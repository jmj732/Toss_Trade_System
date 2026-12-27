package com.jmj.trade.monitoring;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import com.jmj.trade.account.AccountSyncService;
import com.jmj.trade.broker.BrokerAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = TradingBackendApplication.class)
class MonitoringHealthCoordinatorIntegrationTest extends PostgresIntegrationTest {

    private static final UUID USER_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final Instant T0 = Instant.parse("2026-09-28T12:00:00Z");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MonitoringHealthService health;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private MonitoringFredSeriesReader fred;
    private MonitoringEventReader events;
    private MonitoringMarketSeriesStore marketSeries;
    private MonitoringPortfolioReader portfolios;
    private MonitoringWatchlistService watchlist;
    private MonitoringEvaluator evaluator;
    private MonitoringEvaluationPersister persister;
    private MutableClock clock;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void reset() {
        jdbc.execute("""
                TRUNCATE monitoring_health_sources, monitoring_health_status, monitoring_health_heartbeats,
                    notification_outbox_events, telegram_notification_deliveries, monitoring_watchlist,
                    monitoring_current_states, monitoring_state_history, monitoring_evaluation_cursors,
                    users CASCADE
                """);
        jdbc.update("INSERT INTO users (id) VALUES (?)", USER_ID);
        jdbc.update("""
                INSERT INTO monitoring_watchlist (id, user_id, symbol, status, levels, evidence,
                    observed_at, created_at, updated_at)
                VALUES (?, ?, 'AAPL', 'WATCH',
                    '{"prepare":1,"confirm":2,"pullback":3,"invalidate":4}'::jsonb, '{}'::jsonb,
                    now(), now(), now())
                """, UUID.randomUUID(), USER_ID);

        fred = mock(MonitoringFredSeriesReader.class);
        events = mock(MonitoringEventReader.class);
        marketSeries = mock(MonitoringMarketSeriesStore.class);
        portfolios = mock(MonitoringPortfolioReader.class);
        watchlist = mock(MonitoringWatchlistService.class);
        evaluator = mock(MonitoringEvaluator.class);
        persister = mock(MonitoringEvaluationPersister.class);
        clock = new MutableClock(T0);

        when(marketSeries.loadRatios(eq(USER_ID), any())).thenReturn(List.of());
        when(portfolios.read(eq(USER_ID), any(), any())).thenReturn(new MonitoringEvaluationContract.PortfolioInput(
                null, List.of(), new MonitoringEvaluationContract.RiskPolicyInput(new BigDecimal("0.25"), null, null)));
        when(watchlist.list(USER_ID)).thenReturn(List.of());
        when(events.load(eq(USER_ID), any(), any())).thenReturn(
                new MonitoringEvaluationContract.EventBatch(List.of(), List.of(), List.of()));
        when(fred.load(USER_ID)).thenReturn(List.of(freshFredSeries(T0)));
    }

    @Test
    void evaluatorContractFailureAlertsOnceThenRecovers() {
        when(evaluator.evaluate(any()))
                .thenThrow(new MonitoringEvaluationException("HTTP_422", new RuntimeException()))
                .thenThrow(new MonitoringEvaluationException("HTTP_422", new RuntimeException()))
                .thenReturn(mock(JsonNode.class));

        var coordinator = coordinator();
        coordinator.runCycle(); // fails -> FAILED alert
        coordinator.runCycle(); // fails again -> deduped
        coordinator.runCycle(); // succeeds -> RECOVERED

        verify(evaluator, times(3)).evaluate(any());
        assertThat(alertCount("FAILED")).isEqualTo(1);
        assertThat(alertCount("HEALTHY")).isEqualTo(1);
        assertThat(overallState()).isEqualTo("HEALTHY");
    }

    @Test
    void staleFredRaisesAlertEvenWhenFingerprintUnchangedAndEvaluatorSkipped() {
        when(evaluator.evaluate(any())).thenReturn(mock(JsonNode.class));

        var coordinator = coordinator();
        coordinator.runCycle(); // fresh, evaluator called once, cursor recorded

        clock.advance(Duration.ofDays(12)); // same inputs, only wall clock advances past freshness
        coordinator.runCycle(); // fingerprint identical -> evaluator NOT called, but FRED now stale

        verify(evaluator, times(1)).evaluate(any());
        assertThat(overallState()).isEqualTo("STALE");
        assertThat(alertCount("STALE")).isEqualTo(1);
    }

    @Test
    void persistenceFailureRecordsHealthAndAlertInSeparateTransaction() {
        when(evaluator.evaluate(any())).thenReturn(mock(JsonNode.class));
        doThrow(new IllegalStateException("db down")).when(persister).persist(eq(USER_ID), any(), any());

        var coordinator = coordinator();
        var outer = new TransactionTemplate(transactionManager);
        outer.executeWithoutResult(status -> {
            coordinator.runCycle();
            status.setRollbackOnly();
        });

        var persistence = jdbc.queryForObject("""
                SELECT state FROM monitoring_health_sources WHERE source_key = ?
                """, String.class, MonitoringHealth.SOURCE_PERSISTENCE);
        assertThat(persistence).isEqualTo("FAILED");
        assertThat(overallState()).isEqualTo("FAILED");
        assertThat(totalAlerts()).isEqualTo(1);
    }

    @Test
    void aUserEvaluationThatKeepsThrowingIsReportedWithoutStoppingOtherUsersOrLeakingDetails() {
        var otherUser = UUID.fromString("55555555-5555-5555-5555-555555555555");
        jdbc.update("INSERT INTO users (id) VALUES (?)", otherUser);
        jdbc.update("""
                INSERT INTO monitoring_watchlist (id, user_id, symbol, status, levels, evidence,
                    observed_at, created_at, updated_at)
                VALUES (?, ?, 'MSFT', 'WATCH',
                    '{"prepare":1,"confirm":2,"pullback":3,"invalidate":4}'::jsonb, '{}'::jsonb,
                    now(), now(), now())
                """, UUID.randomUUID(), otherUser);
        // The failing user sorts first, so evaluating the other one proves per-user isolation.
        when(fred.load(USER_ID)).thenThrow(new IllegalStateException("secret-token-in-message"))
                .thenThrow(new IllegalStateException("secret-token-in-message"))
                .thenReturn(List.of(freshFredSeries(T0)));
        when(fred.load(otherUser)).thenReturn(List.of(freshFredSeries(T0)));
        when(portfolios.read(eq(otherUser), any(), any())).thenReturn(new MonitoringEvaluationContract.PortfolioInput(
                null, List.of(), new MonitoringEvaluationContract.RiskPolicyInput(new BigDecimal("0.25"), null, null)));
        when(events.load(eq(otherUser), any(), any())).thenReturn(
                new MonitoringEvaluationContract.EventBatch(List.of(), List.of(), List.of()));
        when(evaluator.evaluate(any())).thenReturn(mock(JsonNode.class));

        var coordinator = coordinator();
        coordinator.runCycle();
        coordinator.runCycle();

        verify(persister).persist(eq(otherUser), any(), any());
        var source = jdbc.queryForMap("""
                SELECT state, last_error, detail, consecutive_failures FROM monitoring_health_sources
                 WHERE source_key = ?
                """, MonitoringHealth.SOURCE_USER_EVALUATION);
        assertThat(source.get("state")).isEqualTo("FAILED");
        assertThat(source.get("last_error")).isEqualTo("IllegalStateException");
        assertThat(source.get("consecutive_failures")).isEqualTo(2);
        assertThat(overallState()).isEqualTo("FAILED");
        var payloads = jdbc.queryForList("""
                SELECT payload::text FROM notification_outbox_events WHERE event_type = 'MONITORING_ALERT'
                """, String.class);
        assertThat(payloads).hasSize(2).allSatisfy(payload -> assertThat(payload)
                .contains("모니터링 이상: 사용자별 평가 실행이 실패함")
                .doesNotContain("secret-token-in-message", USER_ID.toString(), otherUser.toString()));

        coordinator.runCycle();

        assertThat(overallState()).isEqualTo("HEALTHY");
        assertThat(jdbc.queryForObject("""
                SELECT payload->'evidence'->>'summary' FROM notification_outbox_events
                 WHERE payload->>'newState' = 'HEALTHY' LIMIT 1
                """, String.class)).isEqualTo("모니터링이 정상으로 돌아왔습니다");
    }

    private MonitoringCoordinator coordinator() {
        @SuppressWarnings("unchecked")
        ObjectProvider<BrokerAdapter> brokers = mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<AccountSyncService> syncServices = mock(ObjectProvider.class);
        return new MonitoringCoordinator(jdbc, objectMapper, brokers, syncServices, fred, events, marketSeries,
                portfolios, watchlist, evaluator, persister, mock(MonitoringThesisTriggerDetector.class), health,
                Duration.ofMinutes(10), clock);
    }

    private static MonitoringEvaluationContract.MetricSeries freshFredSeries(Instant asOf) {
        return new MonitoringEvaluationContract.MetricSeries("rates.real_10y", "percent", "FRED", "DAILY",
                List.of(new MonitoringEvaluationContract.MetricPoint("2.5", asOf, asOf)));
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

    private static final class MutableClock extends Clock {

        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            this.instant = this.instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
