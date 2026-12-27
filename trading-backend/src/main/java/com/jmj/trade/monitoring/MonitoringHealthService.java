package com.jmj.trade.monitoring;

import com.jmj.trade.notification.NotificationEventType;
import com.jmj.trade.notification.NotificationOutboxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * P0-1 core: turns per-source outcomes into a system-wide health state and, on a worsening or a
 * recovery, fans a {@code MONITORING_ALERT} out to every monitored user. All writes and alerts run
 * in an independent {@code REQUIRES_NEW} transaction so a rolled-back persistence attempt still
 * leaves a durable health record and its alert. Alert decisions are made against the last ALERTED
 * state (not the last observed state) with a flapping cooldown, so silence never means "healthy".
 */
@Service
class MonitoringHealthService {

    private static final Logger LOG = LoggerFactory.getLogger(MonitoringHealthService.class);

    private final JdbcTemplate jdbc;
    private final MonitoringHealthStore store;
    private final NotificationOutboxWriter notifications;
    private final TransactionTemplate requiresNew;
    private final Clock clock;
    private final Instant startedAt;

    private final Duration alertCooldown;
    private final Duration heartbeatTimeout;
    private final int fredDailyMaxBusinessDays;
    private final int fredFxMaxDays;
    private final Duration secStaleAfter;
    private final Duration telegramBacklogStaleAfter;
    private final boolean secIngestionEnabled;
    private final boolean fredIngestionEnabled;

    @Autowired
    MonitoringHealthService(
            JdbcTemplate jdbc,
            MonitoringHealthStore store,
            NotificationOutboxWriter notifications,
            PlatformTransactionManager transactionManager,
            @Value("${monitoring.health.alert-cooldown:PT30M}") Duration alertCooldown,
            @Value("${monitoring.health.heartbeat-timeout:PT45M}") Duration heartbeatTimeout,
            @Value("${monitoring.health.fred-daily-max-business-days:4}") int fredDailyMaxBusinessDays,
            @Value("${monitoring.health.fred-fx-max-days:12}") int fredFxMaxDays,
            @Value("${monitoring.health.sec-stale-after:P1D}") Duration secStaleAfter,
            @Value("${monitoring.health.telegram-backlog-stale-after:PT30M}") Duration telegramBacklogStaleAfter,
            @Value("${market-events.providers.sec.enabled:false}") boolean secIngestionEnabled,
            @Value("${market-events.providers.fred.enabled:false}") boolean fredIngestionEnabled
    ) {
        this(jdbc, store, notifications, transactionManager, Clock.systemUTC(), alertCooldown, heartbeatTimeout,
                fredDailyMaxBusinessDays, fredFxMaxDays, secStaleAfter, telegramBacklogStaleAfter,
                secIngestionEnabled, fredIngestionEnabled);
    }

    MonitoringHealthService(
            JdbcTemplate jdbc,
            MonitoringHealthStore store,
            NotificationOutboxWriter notifications,
            PlatformTransactionManager transactionManager,
            Clock clock,
            Duration alertCooldown,
            Duration heartbeatTimeout,
            int fredDailyMaxBusinessDays,
            int fredFxMaxDays,
            Duration secStaleAfter,
            Duration telegramBacklogStaleAfter,
            boolean secIngestionEnabled,
            boolean fredIngestionEnabled
    ) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.store = Objects.requireNonNull(store, "store");
        this.notifications = Objects.requireNonNull(notifications, "notifications");
        this.requiresNew = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.startedAt = clock.instant();
        this.alertCooldown = Objects.requireNonNull(alertCooldown, "alertCooldown");
        this.heartbeatTimeout = Objects.requireNonNull(heartbeatTimeout, "heartbeatTimeout");
        this.fredDailyMaxBusinessDays = fredDailyMaxBusinessDays;
        this.fredFxMaxDays = fredFxMaxDays;
        this.secStaleAfter = Objects.requireNonNull(secStaleAfter, "secStaleAfter");
        this.telegramBacklogStaleAfter = Objects.requireNonNull(telegramBacklogStaleAfter, "telegramBacklogStaleAfter");
        this.secIngestionEnabled = secIngestionEnabled;
        this.fredIngestionEnabled = fredIngestionEnabled;
    }

    /** The users monitoring evaluates — the same set the alert fan-out targets. */
    List<UUID> monitoredUsers() {
        return jdbc.query("""
                SELECT user_id FROM broker_connections
                 WHERE status = 'ACTIVE' AND deleted_at IS NULL
                UNION
                SELECT user_id FROM monitoring_watchlist
                ORDER BY user_id
                """, (rs, rowNum) -> rs.getObject(1, UUID.class));
    }

    /**
     * Records a full monitoring cycle: the heartbeat, every source the coordinator observed, plus
     * the system-derived sources (SEC ingestion backlog, Telegram delivery backlog), then evaluates
     * the overall state and alerts. Sources absent from {@code observed} keep their prior row — a
     * fingerprint-skipped cycle must not age the evaluator, but FRED freshness is still recorded.
     */
    void publishCycle(
            Collection<MonitoringHealth.SourceObservation> observed,
            Instant cycleStart,
            Instant cycleEnd,
            boolean failed,
            Set<UUID> users
    ) {
        requiresNew.executeWithoutResult(status -> {
            var duration = Math.max(0, Duration.between(cycleStart, cycleEnd).toMillis());
            store.insertHeartbeat(cycleStart, cycleEnd, failed ? "FAILURE" : "SUCCESS", duration,
                    failed ? "cycle did not complete" : null);
            for (var observation : observed) {
                store.upsertSource(observation, cycleEnd);
            }
            store.upsertSource(secIngestionObservation(cycleEnd), cycleEnd);
            store.upsertSource(telegramBacklogObservation(cycleEnd), cycleEnd);
            if (!failed) {
                store.upsertSource(MonitoringHealth.SourceObservation.healthy(
                        MonitoringHealth.SOURCE_HEARTBEAT, cycleEnd, cycleEnd), cycleEnd);
            }
            evaluateAndAlert(cycleEnd, users);
        });
    }

    /** Independent watchdog: raises heartbeat STALE/FAILED when the loop stops beating, then alerts. */
    void runWatchdog(Instant now) {
        requiresNew.executeWithoutResult(status -> {
            store.upsertSource(heartbeatObservation(now), now);
            evaluateAndAlert(now, Set.copyOf(monitoredUsers()));
        });
    }

    MonitoringHealth.Snapshot snapshot() {
        var sources = store.readSources();
        var overall = overallState(sources);
        var since = jdbc.query("""
                SELECT since FROM monitoring_health_status WHERE subject_key = ?
                """, (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class), MonitoringHealth.SUBJECT_KEY)
                .stream().filter(Objects::nonNull).findFirst().map(OffsetDateTime::toInstant).orElse(null);
        return new MonitoringHealth.Snapshot(overall, since, sources);
    }

    private void evaluateAndAlert(Instant now, Set<UUID> users) {
        var sources = store.readSources();
        var overall = overallState(sources);
        var lock = store.lockStatus(now);
        var lastAlerted = lock.lastAlertedState();

        var decision = decide(overall, lastAlerted, lock.lastWorseAlertedState(), lock.lastWorseAlertAt(), now);
        var since = overall == lock.state() ? lock.since() : now;

        if (decision.alert()) {
            emit(users, lastAlerted, overall, sources, now);
        }
        store.writeStatus(overall, lock.state(), decision.newLastAlerted(), decision.newLastWorseAlerted(),
                decision.newLastWorseAlertAt(), since, now);
    }

    private AlertDecision decide(
            MonitoringHealthState overall,
            MonitoringHealthState lastAlerted,
            MonitoringHealthState lastWorseAlerted,
            Instant lastWorseAlertAt,
            Instant now
    ) {
        if (overall.isWorseThan(lastAlerted)) {
            var escalation = lastWorseAlerted == null || overall.isWorseThan(lastWorseAlerted);
            var cooledDown = lastWorseAlertAt == null
                    || !now.isBefore(lastWorseAlertAt.plus(alertCooldown));
            if (escalation || cooledDown) {
                return new AlertDecision(true, overall, overall, now);
            }
            // Suppressed by the flapping cooldown: defer, don't drop. State advances but the alerted
            // marker stays, so the next cycle or watchdog tick re-sends while it remains this bad.
            return new AlertDecision(false, lastAlerted, lastWorseAlerted, lastWorseAlertAt);
        }
        if (overall.isHealthy() && !lastAlerted.isHealthy()) {
            // Recovery alerts once and is never gated by the cooldown, but it deliberately KEEPS the
            // last-worse marker and timestamp: otherwise a HEALTHY<->DEGRADED flap would re-alert on
            // every dip, which is exactly the spam the cooldown exists to stop.
            return new AlertDecision(true, MonitoringHealthState.HEALTHY, lastWorseAlerted, lastWorseAlertAt);
        }
        // De-escalation (still not healthy) or unchanged: no alert, but track the current level so a
        // later re-escalation alerts again.
        return new AlertDecision(false, overall, overall, lastWorseAlertAt);
    }

    private void emit(
            Set<UUID> users,
            MonitoringHealthState previous,
            MonitoringHealthState current,
            List<MonitoringHealth.SourceRow> sources,
            Instant now
    ) {
        var alertId = UUID.randomUUID();
        var evidence = evidence(current, sources);
        var payload = new LinkedHashMap<String, Object>();
        payload.put("scope", MonitoringHealth.SCOPE);
        payload.put("subjectKey", MonitoringHealth.SUBJECT_KEY);
        payload.put("previousState", previous.name());
        payload.put("newState", current.name());
        payload.put("evidence", evidence);
        payload.put("observedAt", now);
        for (var userId : users) {
            var sourceId = UUID.nameUUIDFromBytes((alertId + ":" + userId).getBytes(StandardCharsets.UTF_8));
            notifications.emit(userId, NotificationEventType.MONITORING_ALERT, sourceId, payload, now);
        }
        LOG.atInfo()
                .addKeyValue("operation", "monitoring_health_alert")
                .addKeyValue("previous_state", previous.name())
                .addKeyValue("new_state", current.name())
                .addKeyValue("user_count", users.size())
                .log("monitoring health alert emitted");
    }

    private LinkedHashMap<String, Object> evidence(
            MonitoringHealthState current,
            List<MonitoringHealth.SourceRow> sources
    ) {
        var details = new ArrayList<LinkedHashMap<String, Object>>();
        var descriptions = new ArrayList<String>();
        for (var source : sources) {
            if (!source.applicable() || source.state().isHealthy()) {
                continue;
            }
            var entry = new LinkedHashMap<String, Object>();
            entry.put("source", source.sourceKey());
            entry.put("state", source.state().name());
            if (source.lastError() != null) {
                entry.put("lastError", source.lastError());
            }
            if (source.dataAsOf() != null) {
                entry.put("dataAsOf", source.dataAsOf());
            }
            if (source.consecutiveFailures() > 0) {
                entry.put("consecutiveFailures", source.consecutiveFailures());
            }
            details.add(entry);
            descriptions.add(describe(source));
        }
        var summary = current.isHealthy()
                ? "모니터링이 정상으로 돌아왔습니다"
                : "모니터링 이상: " + String.join(", ", descriptions);
        var evidence = new LinkedHashMap<String, Object>();
        evidence.put("summary", summary);
        evidence.put("details", details);
        return evidence;
    }

    /** 사용자에게 보이는 한 항목 설명. 오류 코드와 예외 이름은 details에만 남긴다. */
    private static String describe(MonitoringHealth.SourceRow source) {
        var subject = switch (source.sourceKey()) {
            case MonitoringHealth.SOURCE_FRED -> "거시경제 자료(FRED)가";
            case MonitoringHealth.SOURCE_SEC -> "SEC 공시 수집이";
            case MonitoringHealth.SOURCE_BROKER_PORTFOLIO -> "증권사 잔고 동기화가";
            case MonitoringHealth.SOURCE_BROKER_QUOTES -> "증권사 시세 조회가";
            case MonitoringHealth.SOURCE_EVALUATOR -> "분석 서비스 평가가";
            case MonitoringHealth.SOURCE_PERSISTENCE -> "평가 결과 저장이";
            case MonitoringHealth.SOURCE_TELEGRAM -> "텔레그램 전송이";
            case MonitoringHealth.SOURCE_HEARTBEAT -> "모니터링 정상 실행 기록이";
            case MonitoringHealth.SOURCE_USER_EVALUATION -> "사용자별 평가 실행이";
            default -> "알 수 없는 점검 항목이";
        };
        var condition = switch (source.state()) {
            case HEALTHY -> "정상임";
            case DEGRADED -> "일부 저하됨";
            case STALE -> "오래됨";
            case FAILED -> "실패함";
        };
        return subject + " " + condition;
    }

    private MonitoringHealthState overallState(List<MonitoringHealth.SourceRow> sources) {
        var overall = MonitoringHealthState.HEALTHY;
        for (var source : sources) {
            if (source.applicable()) {
                overall = MonitoringHealthState.worst(overall, source.state());
            }
        }
        return overall;
    }

    private MonitoringHealth.SourceObservation heartbeatObservation(Instant now) {
        var lastSuccess = store.latestSuccessfulHeartbeat();
        var reference = lastSuccess == null || lastSuccess.isBefore(startedAt) ? startedAt : lastSuccess;
        var age = Duration.between(reference, now);
        if (age.compareTo(heartbeatTimeout.multipliedBy(2)) > 0) {
            return MonitoringHealth.SourceObservation.failed(MonitoringHealth.SOURCE_HEARTBEAT,
                    MonitoringHealthState.FAILED, "HEARTBEAT_TIMEOUT",
                    "no successful monitoring cycle for " + age.toMinutes() + " minutes");
        }
        if (age.compareTo(heartbeatTimeout) > 0) {
            return MonitoringHealth.SourceObservation.failed(MonitoringHealth.SOURCE_HEARTBEAT,
                    MonitoringHealthState.STALE, "HEARTBEAT_STALE",
                    "no successful monitoring cycle for " + age.toMinutes() + " minutes");
        }
        return new MonitoringHealth.SourceObservation(MonitoringHealth.SOURCE_HEARTBEAT,
                MonitoringHealthState.HEALTHY, false, true, false, lastSuccess, lastSuccess, null, null);
    }

    private MonitoringHealth.SourceObservation secIngestionObservation(Instant now) {
        if (!secIngestionEnabled) {
            return MonitoringHealth.SourceObservation.notApplicable(MonitoringHealth.SOURCE_SEC);
        }
        var latest = jdbc.query("""
                SELECT status, completed_at, last_error FROM market_event_ingestion_runs
                 WHERE provider = 'SEC' ORDER BY started_at DESC LIMIT 1
                """, (rs, rowNum) -> new IngestionRun(rs.getString("status"),
                rs.getObject("completed_at", OffsetDateTime.class), rs.getString("last_error")))
                .stream().findFirst().orElse(null);
        if (latest == null) {
            return MonitoringHealth.SourceObservation.failed(MonitoringHealth.SOURCE_SEC,
                    MonitoringHealthState.DEGRADED, "NO_RUNS", "SEC ingestion has never run");
        }
        if ("FAILED".equals(latest.status())) {
            return MonitoringHealth.SourceObservation.failed(MonitoringHealth.SOURCE_SEC,
                    MonitoringHealthState.FAILED, "INGESTION_FAILED", "latest SEC ingestion run failed");
        }
        var completedAt = latest.completedAt() == null ? null : latest.completedAt().toInstant();
        if (completedAt != null && completedAt.isBefore(now.minus(secStaleAfter))) {
            return new MonitoringHealth.SourceObservation(MonitoringHealth.SOURCE_SEC,
                    MonitoringHealthState.STALE, false, true, false, completedAt, completedAt, "STALE",
                    "no successful SEC ingestion within freshness window");
        }
        return MonitoringHealth.SourceObservation.healthy(MonitoringHealth.SOURCE_SEC, completedAt, completedAt);
    }

    private MonitoringHealth.SourceObservation telegramBacklogObservation(Instant now) {
        var oldest = jdbc.query("""
                SELECT MIN(created_at) FROM telegram_notification_deliveries
                 WHERE status IN ('PENDING', 'IN_FLIGHT')
                """, (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class))
                .stream().filter(Objects::nonNull).findFirst().map(OffsetDateTime::toInstant).orElse(null);
        if (oldest == null) {
            return MonitoringHealth.SourceObservation.healthy(MonitoringHealth.SOURCE_TELEGRAM, now, null);
        }
        if (oldest.isBefore(now.minus(telegramBacklogStaleAfter))) {
            return new MonitoringHealth.SourceObservation(MonitoringHealth.SOURCE_TELEGRAM,
                    MonitoringHealthState.DEGRADED, false, true, false, null, oldest, "DELIVERY_BACKLOG",
                    "oldest pending Telegram delivery exceeds backlog window");
        }
        return MonitoringHealth.SourceObservation.healthy(MonitoringHealth.SOURCE_TELEGRAM, now, oldest);
    }

    int fredDailyMaxBusinessDays() {
        return fredDailyMaxBusinessDays;
    }

    int fredFxMaxDays() {
        return fredFxMaxDays;
    }

    boolean fredIngestionEnabled() {
        return fredIngestionEnabled;
    }

    private record AlertDecision(
            boolean alert,
            MonitoringHealthState newLastAlerted,
            MonitoringHealthState newLastWorseAlerted,
            Instant newLastWorseAlertAt
    ) {
    }

    private record IngestionRun(String status, OffsetDateTime completedAt, String lastError) {
    }
}
