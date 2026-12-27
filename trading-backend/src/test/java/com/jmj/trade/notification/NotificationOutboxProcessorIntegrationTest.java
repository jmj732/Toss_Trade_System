package com.jmj.trade.notification;

import com.jmj.trade.TradingBackendApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

// concurrentSweepsPartitionTheBacklogWithoutDoubleProcessing runs 4 threads concurrently;
// the suite-wide default pool size (2, set in pom.xml) would serialize rather than deadlock
// them, but this keeps the test's own concurrency genuinely unconstrained by pool size.
@SpringBootTest(
        classes = TradingBackendApplication.class,
        properties = {
                "spring.datasource.hikari.maximum-pool-size=4",
                "notification.telegram.enabled=true",
                "notification.telegram.bot-token=test-token",
                "notification.telegram.chat-id=123456",
                "notification.telegram.user-id=11111111-1111-1111-1111-111111111111",
                "notification.telegram.interval=PT1H",
                "notification.telegram.initial-delay=PT1H"
        })
class NotificationOutboxProcessorIntegrationTest extends com.jmj.trade.PostgresIntegrationTest {

    private static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_USER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private NotificationOutboxProcessor processor;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Autowired
    private TelegramDeliverySettings telegramSettings;

    @BeforeEach
    void setUp() {
        jdbc.execute("TRUNCATE telegram_notification_deliveries, inbox_messages, notifications, "
                + "notification_outbox_events, users CASCADE");
        jdbc.update("INSERT INTO users (id) VALUES (?)", USER_ID);
        jdbc.update("INSERT INTO users (id) VALUES (?)", OTHER_USER_ID);
    }

    @Test
    void processesAnUnprocessedRowIntoANotificationAndMarksItProcessed() {
        var outboxId = insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(),
                "{}");

        var result = processor.process(10);

        assertThat(result.processed()).isEqualTo(1);
        var stored = jdbc.queryForMap(
                "SELECT title, body, user_id, read_at FROM notifications WHERE outbox_event_id = ?",
                outboxId);
        assertThat(stored.get("title")).isEqualTo("Portfolio sync completed");
        assertThat(stored.get("user_id")).isEqualTo(USER_ID);
        assertThat(stored.get("read_at")).isNull();
        assertThat(jdbc.queryForObject(
                "SELECT processed_at FROM notification_outbox_events WHERE id = ?",
                OffsetDateTime.class, outboxId)).isNotNull();
    }

    @Test
    void recordsAnInboxRowForTheNotificationConsumer() {
        var outboxId = insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(),
                "{}");

        assertThat(processor.process(10).processed()).isEqualTo(1);

        var inbox = jdbc.queryForMap("""
                SELECT consumer_name, event_type, processed_at
                  FROM inbox_messages WHERE event_id = ?
                """, outboxId);
        assertThat(inbox.get("consumer_name")).isEqualTo("notification-center");
        assertThat(inbox.get("event_type")).isEqualTo("SYNC_SUCCEEDED");
        assertThat(inbox.get("processed_at")).isNotNull();
    }

    @Test
    void leavesAlreadyProcessedRowsUntouchedOnTheNextSweep() {
        insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(), "{}");

        assertThat(processor.process(10).processed()).isEqualTo(1);
        assertThat(processor.process(10).processed()).isZero();
        assertThat(count("notifications")).isEqualTo(1);
    }

    @Test
    void reprocessingAnOutboxRowAfterACrashBeforeTheProcessedAtWriteIsANoOp() {
        var outboxId = insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(),
                "{}");
        assertThat(processor.process(10).processed()).isEqualTo(1);
        var notificationId = jdbc.queryForObject(
                "SELECT id FROM notifications WHERE outbox_event_id = ?", UUID.class, outboxId);

        // Simulate a crash between the notifications insert and the processed_at write: the
        // outbox row looks unprocessed again, so the sweep picks it up a second time.
        jdbc.update("UPDATE notification_outbox_events SET processed_at = NULL WHERE id = ?", outboxId);

        assertThat(processor.process(10).processed()).isEqualTo(1);
        assertThat(count("notifications")).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT id FROM notifications WHERE outbox_event_id = ?", UUID.class, outboxId))
                .isEqualTo(notificationId);
        assertThat(jdbc.queryForObject(
                "SELECT processed_at FROM notification_outbox_events WHERE id = ?",
                OffsetDateTime.class, outboxId)).isNotNull();
    }

    @Test
    void batchSizeCapsHowManyRowsOneSweepClaims() {
        for (var i = 0; i < 5; i++) {
            insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(), "{}");
        }

        assertThat(processor.process(3).processed()).isEqualTo(3);
        assertThat(processor.process(3).processed()).isEqualTo(2);
        assertThat(processor.process(3).processed()).isZero();
    }

    @Test
    void concurrentSweepsPartitionTheBacklogWithoutDoubleProcessing() throws InterruptedException {
        var total = 40;
        for (var i = 0; i < total; i++) {
            insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(), "{}");
        }

        var start = new CountDownLatch(1);
        Callable<Integer> drain = () -> {
            start.await(5, TimeUnit.SECONDS);
            var processed = 0;
            NotificationOutboxProcessor.ProcessResult result;
            do {
                result = processor.process(4);
                processed += result.processed();
            } while (result.processed() > 0);
            return processed;
        };

        var futures = new ArrayList<Future<Integer>>();
        try (var executor = Executors.newFixedThreadPool(4)) {
            for (var i = 0; i < 4; i++) {
                futures.add(executor.submit(drain));
            }
            start.countDown();
            var sum = 0;
            for (var future : futures) {
                sum += get(future);
            }
            assertThat(sum).isEqualTo(total);
        }
        assertThat(count("notifications")).isEqualTo(total);
        assertThat(countWhere("notification_outbox_events", "processed_at IS NULL")).isZero();
    }

    @Test
    void aPoisonRowIsSkippedWithoutBlockingLaterValidRows() {
        // The payload column is JSONB, so malformed JSON syntax can never reach this table; the
        // realistic poison case is a row whose event_type does not match any known enum constant
        // (e.g. a stale row from a renamed/removed type, or a manual DB intervention).
        var poisonId = insertRawOutboxEvent("UNKNOWN_EVENT_TYPE", UUID.randomUUID(), "{}");
        var validId = insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(), "{}");

        var result = processor.process(10);

        assertThat(result.processed()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT processed_at FROM notification_outbox_events WHERE id = ?",
                OffsetDateTime.class, poisonId)).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE outbox_event_id = ?",
                Long.class, poisonId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT processed_at FROM notification_outbox_events WHERE id = ?",
                OffsetDateTime.class, validId)).isNotNull();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notifications WHERE outbox_event_id = ?",
                Long.class, validId)).isEqualTo(1);
    }

    @Test
    void rendersEachEventTypeWithReadableTitleAndBody() {
        insertOutboxEvent(NotificationEventType.SYNC_FAILED, UUID.randomUUID(),
                """
                        {"connectionId":"%s","syncRunId":"%s","errorCode":"BROKER_TEMPORARY"}"""
                        .formatted(UUID.randomUUID(), UUID.randomUUID()));
        insertOutboxEvent(NotificationEventType.ANALYSIS_SUCCEEDED, UUID.randomUUID(),
                """
                        {"connectionId":"%s","analysisRunId":"%s"}"""
                        .formatted(UUID.randomUUID(), UUID.randomUUID()));
        insertOutboxEvent(NotificationEventType.ANALYSIS_FAILED, UUID.randomUUID(),
                """
                        {"connectionId":"%s","analysisRunId":"%s","errorCode":"ANALYSIS_UPSTREAM_UNAVAILABLE"}"""
                        .formatted(UUID.randomUUID(), UUID.randomUUID()));
        insertOutboxEvent(NotificationEventType.EVENT_CREATED, UUID.randomUUID(),
                """
                        {"connectionId":"%s","eventId":"%s","type":"EARNINGS","affectedSymbols":["NVDA","AAPL"]}"""
                        .formatted(UUID.randomUUID(), UUID.randomUUID()));
        insertOutboxEvent(NotificationEventType.ORDER_RESULT, UUID.randomUUID(),
                """
                        {"orderIntentId":"%s","symbol":"NVDA","status":"COMPLETED","terminalReason":null}"""
                        .formatted(UUID.randomUUID()));
        insertOutboxEvent(NotificationEventType.ORDER_RESULT, UUID.randomUUID(),
                """
                        {"orderIntentId":"%s","symbol":"NVDA","status":"REJECTED","terminalReason":"BROKER_REJECTED"}"""
                        .formatted(UUID.randomUUID()));

        assertThat(processor.process(10).processed()).isEqualTo(6);

        var rows = jdbc.queryForList("SELECT type, title, body FROM notifications ORDER BY created_at, id");
        assertThat(titleFor(rows, "SYNC_FAILED")).isEqualTo("Portfolio sync failed");
        assertThat(bodyFor(rows, "SYNC_FAILED")).contains("BROKER_TEMPORARY");
        assertThat(titleFor(rows, "ANALYSIS_SUCCEEDED")).isEqualTo("Portfolio analysis completed");
        assertThat(bodyFor(rows, "ANALYSIS_FAILED")).contains("ANALYSIS_UPSTREAM_UNAVAILABLE");
        assertThat(bodyFor(rows, "EVENT_CREATED")).contains("EARNINGS").contains("NVDA").contains("AAPL");
        assertThat(rows.stream().filter(row -> "ORDER_RESULT".equals(row.get("type")))
                .map(row -> (String) row.get("body")))
                .anySatisfy(body -> assertThat(body).contains("no additional reason"))
                .anySatisfy(body -> assertThat(body).contains("BROKER_REJECTED"));
    }

    @Test
    void rendersMonitoringStateTransitionsAsShortAlerts() {
        var id = insertRawOutboxEvent("MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"MARKET","subjectKey":"MARKET","previousState":"NORMAL",
                 "newState":"RISK_TRANSITION","evidence":{"summary":"HY OAS 10D +45bp"},
                 "observedAt":"2026-09-27T08:00:00Z"}
                """);

        assertThat(processor.process(10).processed()).isEqualTo(1);

        var stored = jdbc.queryForMap(
                "SELECT type, title, body FROM notifications WHERE outbox_event_id = ?", id);
        assertThat(stored.get("type")).isEqualTo("MONITORING_ALERT");
        assertThat(stored.get("title")).isEqualTo("[MARKET] RISK_TRANSITION");
        assertThat(stored.get("body")).isEqualTo(
                "변화: NORMAL → RISK_TRANSITION\n대상: MARKET\n근거: HY OAS 10D +45bp");
    }

    @Test
    void rendersSystemHealthAlertsInPlainKorean() {
        var id = insertRawOutboxEvent("MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"SYSTEM","subjectKey":"SYSTEM_HEALTH","previousState":"HEALTHY","newState":"STALE",
                 "evidence":{"summary":"모니터링 이상: 거시경제 자료(FRED)가 오래됨"}}
                """);

        processor.process(10);

        var stored = jdbc.queryForMap("SELECT title, body FROM notifications WHERE outbox_event_id = ?", id);
        assertThat(stored.get("title")).isEqualTo("[모니터링] 이상 감지");
        assertThat(stored.get("body"))
                .isEqualTo("모니터링 이상: 거시경제 자료(FRED)가 오래됨\n상태 변화: 정상 → 지연");
    }

    @Test
    void rendersThesisTriggerReviewWithTickerLevelAndDistanceOnly() {
        var id = insertRawOutboxEvent("MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"THESIS_REVIEW","alertType":"REVIEW","subjectKey":"AAPL","level":"BREACH",
                 "distancePct":"-2.50","sessionDate":"2026-10-09","thesisStatusChanged":false,
                 "orderAction":"NONE"}
                """);

        assertThat(processor.process(10).processed()).isEqualTo(1);

        var stored = jdbc.queryForMap(
                "SELECT type, title, body FROM notifications WHERE outbox_event_id = ?", id);
        assertThat(stored.get("type")).isEqualTo("MONITORING_ALERT");
        assertThat(stored.get("title")).isEqualTo("[THESIS REVIEW] AAPL BREACH");
        assertThat(stored.get("body")).isEqualTo(
                "투자 논리 재검토 필요 — 자동 무효화·주문 없음\n대상: AAPL\n수준: BREACH\n무효화 기준 대비: -2.50%");
    }

    @Test
    void rendersPersistedRiskEventIdentityAndSourceWithoutRawPrices() {
        var eventId = UUID.randomUUID();
        var id = insertRawOutboxEvent("MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"THESIS_REVIEW","alertType":"REVIEW","subjectKey":"LUNR","level":"BREACH",
                 "eventId":"%s","incidentId":"%s","eventType":"PRICE_RISK_BREACH",
                 "transition":"NORMAL_TO_PRICE_RISK_BREACH","severity":"CRITICAL",
                 "priceBasis":"REGULAR_CLOSE","priceSession":"REGULAR_CLOSE","priceSource":"TOSS",
                 "sessionDate":"2026-10-16","observedAt":"2026-10-16T20:00:00Z",
                 "observedPrice":10.90,"triggerPrice":11.1883,"distancePct":"-2.58",
                 "thesisStatusChanged":false,"orderAction":"NONE"}
                """.formatted(eventId, UUID.randomUUID()));

        assertThat(processor.process(10).processed()).isEqualTo(1);

        var stored = jdbc.queryForMap(
                "SELECT title, body FROM notifications WHERE outbox_event_id = ?", id);
        assertThat(stored.get("title")).isEqualTo("[THESIS REVIEW] LUNR BREACH");
        assertThat(stored.get("body").toString()).contains(eventId.toString())
                .contains("NORMAL_TO_PRICE_RISK_BREACH")
                .contains("REGULAR_CLOSE")
                .contains("2026-10-16T20:00:00Z")
                .contains("-2.58%")
                .doesNotContain("10.9")
                .doesNotContain("11.1883");
    }

    @Test
    void telegramDeliversOnlyMonitoringAlertsForTheConfiguredUser() {
        var allowedId = insertRawOutboxEvent(USER_ID, "MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"MARKET","subjectKey":"MARKET","previousState":"NORMAL",
                 "newState":"RISK_TRANSITION","evidence":{"summary":"HY OAS 10D +45bp"},
                 "observedAt":"2026-09-27T08:00:00Z"}
                """);
        insertRawOutboxEvent(OTHER_USER_ID, "MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"MARKET","subjectKey":"MARKET","previousState":"NORMAL",
                 "newState":"RISK_TRANSITION","evidence":{"summary":"private alert"},
                 "observedAt":"2026-09-27T08:00:00Z"}
                """);
        insertOutboxEvent(NotificationEventType.SYNC_SUCCEEDED, UUID.randomUUID(), "{}");
        processor.process(10);
        var sender = new RecordingTelegramSender();
        var delivery = new TelegramNotificationDeliveryProcessor(
                jdbc, transactionManager, telegramSettings, sender);

        assertThat(delivery.process(10)).isEqualTo(1);

        assertThat(sender.messages).hasSize(1);
        assertThat(sender.messages.get(0)).contains("[MARKET] RISK_TRANSITION")
                .contains("HY OAS 10D +45bp").doesNotContain("private alert");
        var attempt = jdbc.queryForMap("""
                SELECT status, attempt_count, sent_at FROM telegram_notification_deliveries
                 WHERE outbox_event_id = ?
                """, allowedId);
        assertThat(attempt.get("status")).isEqualTo("SENT");
        assertThat(attempt.get("attempt_count")).isEqualTo(1);
        assertThat(attempt.get("sent_at")).isNotNull();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM telegram_notification_deliveries d
                  JOIN notification_outbox_events e ON e.id = d.outbox_event_id
                 WHERE e.user_id = ? OR e.event_type <> 'MONITORING_ALERT'
                """, Long.class, OTHER_USER_ID)).isZero();
    }

    @Test
    void persistsFailuresAndRetriesThemAfterBackoff() {
        var outboxId = insertOutboxEvent("MONITORING_ALERT", UUID.randomUUID(), """
                {"scope":"WATCHLIST","subjectKey":"ONTO","previousState":"WATCH",
                 "newState":"PREPARE","evidence":{"summary":"price entered prepare zone"},
                 "observedAt":"2026-09-27T08:00:00Z"}
                """);
        processor.process(10);
        var sender = new RecordingTelegramSender();
        sender.failuresRemaining = 1;
        var delivery = new TelegramNotificationDeliveryProcessor(
                jdbc, transactionManager, telegramSettings, sender);

        assertThat(delivery.process(10)).isEqualTo(1);
        var failedAttempt = jdbc.queryForMap("""
                SELECT status, attempt_count, last_error, sent_at
                  FROM telegram_notification_deliveries WHERE outbox_event_id = ?
                """, outboxId);
        assertThat(failedAttempt.get("status")).isEqualTo("PENDING");
        assertThat(failedAttempt.get("attempt_count")).isEqualTo(1);
        assertThat(failedAttempt.get("last_error")).isEqualTo("TEST_FAILURE");
        assertThat(failedAttempt.get("sent_at")).isNull();

        jdbc.update("UPDATE telegram_notification_deliveries SET next_attempt_at = ? "
                        + "WHERE outbox_event_id = ?",
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1), outboxId);
        assertThat(delivery.process(10)).isEqualTo(1);

        var sentAttempt = jdbc.queryForMap("""
                SELECT status, attempt_count, sent_at FROM telegram_notification_deliveries
                 WHERE outbox_event_id = ?
                """, outboxId);
        assertThat(sentAttempt.get("status")).isEqualTo("SENT");
        assertThat(sentAttempt.get("attempt_count")).isEqualTo(2);
        assertThat(sentAttempt.get("sent_at")).isNotNull();
        assertThat(sender.messages).hasSize(1);
        assertThat(sender.messages.get(0)).contains("ONTO");
    }

    @Test
    void telegramFailureAndRetryKeepThePersistedRiskEventIdentityAndDoNotCreateAnotherEvent() {
        var eventId = UUID.randomUUID();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO monitoring_state_history (
                    id, user_id, scope, subject_key, previous_state, new_state, source_type,
                    source_event_id, evidence, observed_at, created_at
                ) VALUES (?, ?, 'THESIS_REVIEW', 'LUNR', 'NEAR', 'PRICE_RISK_BREACH',
                    'CONFIRMED_THESIS_PRICE_TRIGGER', ?, CAST(? AS jsonb), ?, ?)
                """, eventId, USER_ID, "risk-event:" + eventId,
                """
                {"eventId":"%s","ticker":"LUNR","thesisRevisionId":null}
                """.formatted(eventId), now, now);
        var outboxId = insertRawOutboxEvent(USER_ID, "MONITORING_ALERT", eventId, """
                {"scope":"THESIS_REVIEW","alertType":"REVIEW","subjectKey":"LUNR","level":"BREACH",
                 "eventId":"%s","eventType":"PRICE_RISK_BREACH","transition":"NEAR_TO_BREACH",
                 "priceBasis":"REGULAR_CLOSE","priceSession":"REGULAR_CLOSE","priceSource":"TOSS",
                 "observedAt":"%s","observedPrice":10.9,"triggerPrice":11.18,
                 "thesisStatusChanged":false,"orderAction":"NONE"}
                """.formatted(eventId, now.toInstant()));
        var settings = new TelegramDeliverySettings(true, "test-token", "test-chat", USER_ID);
        var relay = new NotificationOutboxProcessor(jdbc, transactionManager, new tools.jackson.databind.ObjectMapper(),
                new com.jmj.trade.inbox.InboxLedger(jdbc), settings);
        assertThat(relay.process(10).processed()).isEqualTo(1);
        var sender = new RecordingTelegramSender();
        sender.failuresRemaining = 1;
        var delivery = new TelegramNotificationDeliveryProcessor(jdbc, transactionManager, settings, sender);

        assertThat(delivery.process(10)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM monitoring_state_history WHERE id = ?",
                Long.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT source_id FROM notification_outbox_events WHERE id = ?",
                UUID.class, outboxId)).isEqualTo(eventId);
        assertThat(jdbc.queryForObject("SELECT status FROM telegram_notification_deliveries WHERE outbox_event_id = ?",
                String.class, outboxId)).isEqualTo("PENDING");

        jdbc.update("UPDATE telegram_notification_deliveries SET next_attempt_at = ? WHERE outbox_event_id = ?",
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1), outboxId);
        assertThat(delivery.process(10)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM monitoring_state_history WHERE id = ?",
                Long.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_outbox_events WHERE source_id = ?",
                Long.class, eventId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT attempt_count FROM telegram_notification_deliveries WHERE outbox_event_id = ?",
                Integer.class, outboxId)).isEqualTo(2);
        assertThat(sender.messages).hasSize(1).allSatisfy(message -> assertThat(message).contains(eventId.toString()));
    }

    private static String titleFor(List<Map<String, Object>> rows, String type) {
        return rows.stream().filter(row -> type.equals(row.get("type")))
                .map(row -> (String) row.get("title")).findFirst().orElseThrow();
    }

    private static String bodyFor(List<Map<String, Object>> rows, String type) {
        return rows.stream().filter(row -> type.equals(row.get("type")))
                .map(row -> (String) row.get("body")).findFirst().orElseThrow();
    }

    private static int get(Future<Integer> future) throws InterruptedException {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException | java.util.concurrent.TimeoutException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private UUID insertOutboxEvent(NotificationEventType type, UUID sourceId, String payloadJson) {
        return insertRawOutboxEvent(type.name(), sourceId, payloadJson);
    }

    private UUID insertOutboxEvent(String type, UUID sourceId, String payloadJson) {
        return insertRawOutboxEvent(type, sourceId, payloadJson);
    }

    private UUID insertRawOutboxEvent(String eventType, UUID sourceId, String payloadJson) {
        return insertRawOutboxEvent(USER_ID, eventType, sourceId, payloadJson);
    }

    private UUID insertRawOutboxEvent(UUID userId, String eventType, UUID sourceId, String payloadJson) {
        var id = UUID.randomUUID();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        jdbc.update("""
                INSERT INTO notification_outbox_events (
                    id, user_id, event_type, source_id, payload, occurred_at, created_at
                ) VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?)
                """, id, userId, eventType, sourceId, payloadJson, now, now);
        return id;
    }

    private static final class RecordingTelegramSender implements TelegramMessageSender {
        private final List<String> messages = new ArrayList<>();
        private int failuresRemaining;

        @Override
        public void send(String message) {
            if (failuresRemaining > 0) {
                failuresRemaining--;
                throw new TelegramDeliveryException("TEST_FAILURE");
            }
            messages.add(message);
        }
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private long countWhere(String table, String predicate) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM " + table + " WHERE " + predicate, Long.class);
    }
}
