-- P0-1: system-level monitoring health (heartbeat, per-source freshness, silent-failure alerts).
-- Health is per-deployment (a single SYSTEM subject), while MONITORING_ALERT notifications still
-- fan out per user. These tables deliberately carry NO foreign key to users: the monitoring loop
-- and the independent watchdog must be able to record health even when no user row is involved,
-- and integration tests that TRUNCATE users CASCADE must not silently wipe health rows (they
-- truncate these tables explicitly instead).

CREATE TABLE monitoring_health_sources (
    source_key VARCHAR(40) PRIMARY KEY,
    state VARCHAR(16) NOT NULL CHECK (state IN ('HEALTHY', 'DEGRADED', 'STALE', 'FAILED')),
    session_scoped BOOLEAN NOT NULL DEFAULT FALSE,
    applicable BOOLEAN NOT NULL DEFAULT TRUE,
    last_successful_fetch TIMESTAMPTZ,
    data_as_of TIMESTAMPTZ,
    consecutive_failures INTEGER NOT NULL DEFAULT 0 CHECK (consecutive_failures >= 0),
    last_error VARCHAR(80),
    detail VARCHAR(400),
    observed_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

-- Single-row overall state (subject_key is always 'SYSTEM_HEALTH'). Alert decisions are made
-- against the LAST ALERTED state, not the last observed state, so dedup/cooldown/recovery survive
-- restarts and concurrent coordinator/watchdog ticks.
CREATE TABLE monitoring_health_status (
    subject_key VARCHAR(40) PRIMARY KEY,
    state VARCHAR(16) NOT NULL CHECK (state IN ('HEALTHY', 'DEGRADED', 'STALE', 'FAILED')),
    previous_state VARCHAR(16),
    last_alerted_state VARCHAR(16),
    last_worse_alerted_state VARCHAR(16),
    last_worse_alert_at TIMESTAMPTZ,
    since TIMESTAMPTZ NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE monitoring_health_heartbeats (
    id UUID PRIMARY KEY,
    cycle_started_at TIMESTAMPTZ NOT NULL,
    cycle_ended_at TIMESTAMPTZ,
    outcome VARCHAR(16) NOT NULL CHECK (outcome IN ('RUNNING', 'SUCCESS', 'FAILURE')),
    duration_ms BIGINT CHECK (duration_ms IS NULL OR duration_ms >= 0),
    detail VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX ix_monitoring_health_heartbeat_success
    ON monitoring_health_heartbeats (cycle_ended_at DESC)
    WHERE outcome = 'SUCCESS';
