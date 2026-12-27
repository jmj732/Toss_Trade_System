package com.jmj.trade.monitoring;

import java.time.Instant;
import java.util.List;

/** Source-key constants and value types shared by the monitoring health pipeline. */
final class MonitoringHealth {

    static final String SUBJECT_KEY = "SYSTEM_HEALTH";
    static final String SCOPE = "SYSTEM";

    static final String SOURCE_FRED = "FRED";
    static final String SOURCE_SEC = "SEC_INGESTION";
    static final String SOURCE_BROKER_PORTFOLIO = "BROKER_PORTFOLIO";
    static final String SOURCE_BROKER_QUOTES = "BROKER_QUOTES";
    static final String SOURCE_EVALUATOR = "EVALUATOR";
    static final String SOURCE_PERSISTENCE = "STATE_PERSISTENCE";
    static final String SOURCE_TELEGRAM = "TELEGRAM_DELIVERY";
    static final String SOURCE_HEARTBEAT = "HEARTBEAT";
    static final String SOURCE_USER_EVALUATION = "USER_EVALUATION";

    private MonitoringHealth() {
    }

    /**
     * A single source's outcome observed during one cycle (coordinator) or watchdog tick.
     * {@code failure} drives the consecutive-failure counter: true increments it, false resets it.
     * When {@code applicable} is false the source is not counted toward the overall state.
     */
    record SourceObservation(
            String sourceKey,
            MonitoringHealthState state,
            boolean sessionScoped,
            boolean applicable,
            boolean failure,
            Instant lastSuccessfulFetch,
            Instant dataAsOf,
            String lastError,
            String detail
    ) {
        static SourceObservation healthy(String sourceKey, Instant lastSuccessfulFetch, Instant dataAsOf) {
            return new SourceObservation(sourceKey, MonitoringHealthState.HEALTHY, false, true, false,
                    lastSuccessfulFetch, dataAsOf, null, null);
        }

        static SourceObservation notApplicable(String sourceKey) {
            return new SourceObservation(sourceKey, MonitoringHealthState.HEALTHY, true, false, false,
                    null, null, null, null);
        }

        static SourceObservation failed(String sourceKey, MonitoringHealthState state, String lastError,
                                        String detail) {
            return new SourceObservation(sourceKey, state, false, true, true, null, null, lastError, detail);
        }
    }

    /** A persisted source row, as returned for the read-only API and overall computation. */
    record SourceRow(
            String sourceKey,
            MonitoringHealthState state,
            boolean sessionScoped,
            boolean applicable,
            Instant lastSuccessfulFetch,
            Instant dataAsOf,
            int consecutiveFailures,
            String lastError,
            String detail
    ) {
    }

    /** Overall snapshot for the read-only API. */
    record Snapshot(MonitoringHealthState overall, Instant since, List<SourceRow> sources) {
    }
}
