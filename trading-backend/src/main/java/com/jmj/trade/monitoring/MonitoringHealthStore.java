package com.jmj.trade.monitoring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * JDBC access to the monitoring-health tables. Callers must run these inside the health service's
 * independent {@code REQUIRES_NEW} transaction; {@link #lockStatus} takes a row lock the same way
 * {@link MonitoringStateStore} does, so a coordinator cycle and a watchdog tick serialise.
 */
@Component
class MonitoringHealthStore {

    private final JdbcTemplate jdbc;

    MonitoringHealthStore(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    void upsertSource(MonitoringHealth.SourceObservation observation, Instant observedAt) {
        var now = now();
        jdbc.update("""
                INSERT INTO monitoring_health_sources (source_key, state, session_scoped, applicable,
                    last_successful_fetch, data_as_of, consecutive_failures, last_error, detail,
                    observed_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source_key) DO UPDATE SET
                    state = EXCLUDED.state,
                    session_scoped = EXCLUDED.session_scoped,
                    applicable = EXCLUDED.applicable,
                    last_successful_fetch = COALESCE(EXCLUDED.last_successful_fetch,
                        monitoring_health_sources.last_successful_fetch),
                    data_as_of = EXCLUDED.data_as_of,
                    consecutive_failures = CASE WHEN ? THEN monitoring_health_sources.consecutive_failures + 1
                        ELSE 0 END,
                    last_error = EXCLUDED.last_error,
                    detail = EXCLUDED.detail,
                    observed_at = EXCLUDED.observed_at,
                    updated_at = EXCLUDED.updated_at
                """,
                observation.sourceKey(), observation.state().name(), observation.sessionScoped(),
                observation.applicable(), offset(observation.lastSuccessfulFetch()),
                offset(observation.dataAsOf()), observation.failure() ? 1 : 0, observation.lastError(),
                observation.detail(), offset(observedAt), now, observation.failure());
    }

    List<MonitoringHealth.SourceRow> readSources() {
        return jdbc.query("""
                SELECT source_key, state, session_scoped, applicable, last_successful_fetch, data_as_of,
                    consecutive_failures, last_error, detail
                  FROM monitoring_health_sources
                 ORDER BY source_key
                """, (rs, rowNum) -> new MonitoringHealth.SourceRow(
                rs.getString("source_key"),
                MonitoringHealthState.parse(rs.getString("state")),
                rs.getBoolean("session_scoped"),
                rs.getBoolean("applicable"),
                instant(rs.getObject("last_successful_fetch", OffsetDateTime.class)),
                instant(rs.getObject("data_as_of", OffsetDateTime.class)),
                rs.getInt("consecutive_failures"),
                rs.getString("last_error"),
                rs.getString("detail")));
    }

    /** Upserts a default HEALTHY row when missing, then locks and returns the current status. */
    StatusRow lockStatus(Instant now) {
        jdbc.update("""
                INSERT INTO monitoring_health_status (subject_key, state, since, observed_at, updated_at)
                VALUES (?, 'HEALTHY', ?, ?, ?)
                ON CONFLICT (subject_key) DO NOTHING
                """, MonitoringHealth.SUBJECT_KEY, offset(now), offset(now), now());
        return jdbc.query("""
                SELECT state, last_alerted_state, last_worse_alerted_state, last_worse_alert_at, since
                  FROM monitoring_health_status
                 WHERE subject_key = ?
                 FOR UPDATE
                """, (rs, rowNum) -> new StatusRow(
                MonitoringHealthState.parse(rs.getString("state")),
                rs.getString("last_alerted_state") == null ? MonitoringHealthState.HEALTHY
                        : MonitoringHealthState.parse(rs.getString("last_alerted_state")),
                rs.getString("last_worse_alerted_state") == null ? null
                        : MonitoringHealthState.parse(rs.getString("last_worse_alerted_state")),
                instant(rs.getObject("last_worse_alert_at", OffsetDateTime.class)),
                instant(rs.getObject("since", OffsetDateTime.class))),
                MonitoringHealth.SUBJECT_KEY).stream().findFirst().orElseThrow();
    }

    void writeStatus(
            MonitoringHealthState state,
            MonitoringHealthState previousState,
            MonitoringHealthState lastAlertedState,
            MonitoringHealthState lastWorseAlertedState,
            Instant lastWorseAlertAt,
            Instant since,
            Instant observedAt
    ) {
        jdbc.update("""
                UPDATE monitoring_health_status SET
                    state = ?, previous_state = ?, last_alerted_state = ?, last_worse_alerted_state = ?,
                    last_worse_alert_at = ?, since = ?, observed_at = ?, updated_at = ?
                 WHERE subject_key = ?
                """, state.name(), previousState == null ? null : previousState.name(),
                lastAlertedState.name(), lastWorseAlertedState == null ? null : lastWorseAlertedState.name(),
                offset(lastWorseAlertAt), offset(since), offset(observedAt), now(),
                MonitoringHealth.SUBJECT_KEY);
    }

    void insertHeartbeat(Instant startedAt, Instant endedAt, String outcome, long durationMs, String detail) {
        jdbc.update("""
                INSERT INTO monitoring_health_heartbeats (id, cycle_started_at, cycle_ended_at, outcome,
                    duration_ms, detail, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), offset(startedAt), offset(endedAt), outcome, durationMs, detail, now());
    }

    Instant latestSuccessfulHeartbeat() {
        return jdbc.query("""
                SELECT MAX(cycle_ended_at) FROM monitoring_health_heartbeats WHERE outcome = 'SUCCESS'
                """, (rs, rowNum) -> instant(rs.getObject(1, OffsetDateTime.class)))
                .stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static OffsetDateTime offset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    record StatusRow(
            MonitoringHealthState state,
            MonitoringHealthState lastAlertedState,
            MonitoringHealthState lastWorseAlertedState,
            Instant lastWorseAlertAt,
            Instant since
    ) {
    }
}
