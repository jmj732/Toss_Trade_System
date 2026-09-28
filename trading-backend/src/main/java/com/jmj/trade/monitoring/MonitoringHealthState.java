package com.jmj.trade.monitoring;

/**
 * Overall and per-source health severity, ordered from best to worst. The overall system state is
 * the worst state among applicable sources; alert decisions compare {@link #rank()} values.
 */
enum MonitoringHealthState {
    HEALTHY(0),
    DEGRADED(1),
    STALE(2),
    FAILED(3);

    private final int rank;

    MonitoringHealthState(int rank) {
        this.rank = rank;
    }

    int rank() {
        return rank;
    }

    boolean isWorseThan(MonitoringHealthState other) {
        return rank > other.rank;
    }

    boolean isHealthy() {
        return this == HEALTHY;
    }

    static MonitoringHealthState worst(MonitoringHealthState left, MonitoringHealthState right) {
        return left.rank >= right.rank ? left : right;
    }

    static MonitoringHealthState parse(String value) {
        if (value == null) {
            return HEALTHY;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            return HEALTHY;
        }
    }
}
