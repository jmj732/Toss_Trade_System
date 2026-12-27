package com.jmj.trade.monitoring;

import com.jmj.trade.PostgresIntegrationTest;
import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(classes = TradingBackendApplication.class)
class MonitoringEvaluationPersisterIntegrationTest extends PostgresIntegrationTest {

    private static final UUID USER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MonitoringStateStore states;

    @Autowired
    private MonitoringEvaluationPersister persister;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE monitoring_state_history, monitoring_current_states, users CASCADE");
        jdbc.update("INSERT INTO users (id) VALUES (?)", USER_ID);
    }

    @Test
    void clearsPolicyBreachFromFreshKnownWeightsEvenWhenContextQualityIsPartial() throws Exception {
        var asOf = Instant.now();
        var policySubject = "POLICY:MAX_CONCENTRATION:SYMBOL:abc123";
        states.observe(USER_ID, "EVENT", policySubject, "BREACH", Map.of("summary", "seed"),
                "RISK_POLICY", "seed", asOf.minusSeconds(1));

        var request = request(asOf, List.of(position("AAPL", "0.10")));
        persister.persist(USER_ID, request, response(request, "PARTIAL",
                "[{\"symbol\":\"AAPL\",\"state\":\"NORMAL\",\"dataQuality\":\"PARTIAL\"}]"));

        assertThat(currentState(policySubject)).isEqualTo("CLEARED");
    }

    @Test
    void canonicalizesNanosecondStateTimestampsBeforeOrderingAndDeduplication() {
        var observedAt = Instant.parse("2026-10-02T12:00:00.123456789Z");
        var canonicalObservedAt = observedAt.truncatedTo(ChronoUnit.MICROS);
        var subject = "POLICY:MAX_CONCENTRATION:SYMBOL:nanosecond";

        var transition = states.observe(USER_ID, "EVENT", subject, "BREACH", Map.of("summary", "seed"),
                "RISK_POLICY", "nanosecond-event", observedAt);

        assertThat(transition).isNotNull();
        assertThat(transition.observedAt()).isEqualTo(canonicalObservedAt);
        assertThat(jdbc.queryForObject("""
                SELECT observed_at FROM monitoring_current_states
                 WHERE user_id = ? AND scope = 'EVENT' AND subject_key = ?
                """, OffsetDateTime.class, USER_ID, subject).toInstant())
                .isEqualTo(canonicalObservedAt);
        assertThat(historyCount(subject)).isEqualTo(1);

        assertThat(states.observe(USER_ID, "EVENT", subject, "BREACH", Map.of("summary", "replay"),
                "RISK_POLICY", "nanosecond-event", observedAt)).isNull();
        assertThat(historyCount(subject)).isEqualTo(1);

        assertThat(states.observe(USER_ID, "EVENT", subject, "CLEARED", Map.of("summary", "stale"),
                "RISK_POLICY", "older-event", observedAt.minusNanos(1_000))).isNull();
        assertThat(currentState(subject)).isEqualTo("BREACH");
        assertThat(historyCount(subject)).isEqualTo(1);
    }

    @Test
    void partiallyPresentNormalAxisDoesNotClearHeldAdverseMarketStateUntilDriverMetricReturns() throws Exception {
        var start = Instant.now().minusSeconds(600);

        // 1) Credit STRESS drives an adverse RISK_TRANSITION effective state.
        var adverse = request(start, List.of());
        persister.persist(USER_ID, adverse, marketResponse(adverse, "RISK_TRANSITION", true,
                creditAxis("STRESS", List.of("credit.hy_oas"), List.of())));
        assertThat(currentMarketState()).isEqualTo("RISK_TRANSITION");

        // 2) Credit reads NORMAL only because its adverse driver metric dropped out (partial axis):
        //    the held state must NOT clear (false-recovery defect guard). Repeat once to prove the
        //    hold survives across consecutive partial evaluations.
        for (var offset : List.of(60, 120)) {
            var partial = request(start.plusSeconds(offset), List.of());
            persister.persist(USER_ID, partial, marketResponse(partial, "NORMAL", false,
                    creditAxis("NORMAL", List.of(), List.of("credit.hy_oas", "credit.hyg_lqd"))));
            assertThat(currentMarketState()).as("partial-NORMAL at +%ss", offset).isEqualTo("RISK_TRANSITION");
        }

        // 3) The adverse driver metric is present again and shows no signal: genuine recovery.
        var recovered = request(start.plusSeconds(180), List.of());
        persister.persist(USER_ID, recovered, marketResponse(recovered, "NORMAL", false,
                creditAxis("NORMAL", List.of(), List.of("credit.hyg_lqd"))));
        assertThat(currentMarketState()).isEqualTo("NORMAL");
    }

    @Test
    void adverseAxisTurningUnknownHoldsEffectiveMarketState() throws Exception {
        var start = Instant.now().minusSeconds(600);
        var adverse = request(start, List.of());
        persister.persist(USER_ID, adverse, marketResponse(adverse, "RISK_TRANSITION", true,
                creditAxis("STRESS", List.of("credit.hy_oas"), List.of())));
        assertThat(currentMarketState()).isEqualTo("RISK_TRANSITION");

        var unknown = request(start.plusSeconds(60), List.of());
        persister.persist(USER_ID, unknown, marketResponse(unknown, "NORMAL", false,
                creditAxis("UNKNOWN", List.of(), List.of())));
        assertThat(currentMarketState()).isEqualTo("RISK_TRANSITION");
    }

    @Test
    void rejectsPartialPositionResponseBeforePersistingAnyState() throws Exception {
        var asOf = Instant.now();
        var request = request(asOf, List.of(position("AAPL", "0.10")));

        assertThatThrownBy(() -> persister.persist(USER_ID, request,
                response(request, "COMPLETE", "[]")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("monitoring evaluation response contract mismatch");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM monitoring_current_states WHERE user_id = ?",
                Integer.class, USER_ID)).isZero();
    }

    private MonitoringEvaluationContract.Request request(
            Instant asOf,
            List<MonitoringEvaluationContract.PositionInput> positions
    ) {
        return new MonitoringEvaluationContract.Request(UUID.randomUUID(), "1", asOf,
                new MonitoringEvaluationContract.MarketInput(List.of(), List.of(), List.of()),
                new MonitoringEvaluationContract.PortfolioInput(asOf, positions,
                        new MonitoringEvaluationContract.RiskPolicyInput(new BigDecimal("0.25"), null, null)),
                List.of(), List.of());
    }

    private JsonNode response(
            MonitoringEvaluationContract.Request request,
            String portfolioQuality,
            String responsePositions
    ) throws Exception {
        return objectMapper.valueToTree(Map.of(
                "requestId", request.requestId().toString(),
                "schemaVersion", "1",
                "asOf", request.asOf().toString(),
                "market", Map.of(
                        "state", "NORMAL",
                        "dataQuality", "PARTIAL",
                        "stateEvidence", List.of(),
                        "contagion", Map.of(
                                "EQUITY", axis(), "CREDIT", axis(), "FUNDING", axis(), "FX", axis()),
                        "yieldDecomposition", Map.of("observationZone", false)),
                "portfolio", Map.of(
                        "dataQuality", portfolioQuality,
                        "policyBreaches", List.of(),
                        "positions", objectMapper.readTree(responsePositions)),
                "events", List.of(),
                "watchlist", List.of()));
    }

    private JsonNode marketResponse(
            MonitoringEvaluationContract.Request request,
            String marketState,
            boolean supported,
            Map<String, Object> creditAxis
    ) {
        return objectMapper.valueToTree(Map.of(
                "requestId", request.requestId().toString(),
                "schemaVersion", "1",
                "asOf", request.asOf().toString(),
                "market", Map.of(
                        "state", marketState,
                        "dataQuality", "PARTIAL",
                        "stateEvidence", supported ? List.of(Map.of("summary", "credit")) : List.of(),
                        "contagion", Map.of(
                                "EQUITY", axis(), "CREDIT", creditAxis, "FUNDING", axis(), "FX", axis()),
                        "yieldDecomposition", Map.of("observationZone", false)),
                "portfolio", Map.of(
                        "dataQuality", "PARTIAL", "policyBreaches", List.of(), "positions", List.of()),
                "events", List.of(),
                "watchlist", List.of()));
    }

    private static Map<String, Object> creditAxis(String status, List<String> signalMetrics, List<String> unknownFields) {
        var signals = signalMetrics.stream().map(metric -> Map.<String, Object>of(
                "metric", metric, "severity", "STRESS", "velocity", Map.of(), "evidence", List.of())).toList();
        return Map.of("status", status, "signals", signals, "unknownFields", unknownFields);
    }

    private String currentMarketState() {
        return jdbc.query("""
                SELECT state FROM monitoring_current_states
                 WHERE user_id = ? AND scope = 'MARKET' AND subject_key = 'US_MARKET'
                """, (resultSet, rowNum) -> resultSet.getString(1), USER_ID).stream().findFirst().orElse("UNKNOWN");
    }

    private static Map<String, Object> axis() {
        return Map.of("status", "UNKNOWN", "signals", List.of(), "unknownFields", List.of());
    }

    private static MonitoringEvaluationContract.PositionInput position(String symbol, String weight) {
        return new MonitoringEvaluationContract.PositionInput(symbol, BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.TEN, new BigDecimal(weight), null, null, null, null, null, null,
                Map.of(), List.of());
    }

    private String currentState(String subject) {
        return jdbc.queryForObject("""
                SELECT state FROM monitoring_current_states
                 WHERE user_id = ? AND scope = 'EVENT' AND subject_key = ?
                """, String.class, USER_ID, subject);
    }

    private int historyCount(String subject) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM monitoring_state_history
                 WHERE user_id = ? AND scope = 'EVENT' AND subject_key = ?
                """, Integer.class, USER_ID, subject);
    }
}
