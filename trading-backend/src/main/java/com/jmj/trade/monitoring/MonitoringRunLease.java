package com.jmj.trade.monitoring;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * 단일 행 DB 리스로 상시 모니터링 사이클의 다중 인스턴스 동시 실행을 막는다.
 * {@code MarketEventIngestionLease} 와 동일한 만료 기반 선점 패턴을 따른다.
 *
 * <p>모니터링 사이클은 {@code MonitoringCoordinator.runCycle()} 안에서 리스를 갱신할 수 없으므로
 * (좌표기는 이 에이전트의 수정 범위 밖이다) TTL 은 최악의 사이클 시간과 스케줄 주기를 넉넉히 웃돌게
 * 설정한다. 사이클 시작 시 {@link #acquire(UUID)} 로 선점하고 종료 시 {@link #release(UUID)} 로
 * 반납하며, 인스턴스가 죽어 반납을 못 하면 TTL 만료 후 다른 인스턴스가 선점한다.
 */
final class MonitoringRunLease {

    static final String NAME = "monitoring-run";

    private final JdbcTemplate jdbc;
    private final Duration ttl;

    MonitoringRunLease(JdbcTemplate jdbc, Duration ttl) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.ttl = Objects.requireNonNull(ttl, "ttl");
        if (!ttl.isPositive()) {
            throw new IllegalArgumentException("ttl must be positive");
        }
    }

    boolean acquire(UUID owner) {
        Objects.requireNonNull(owner, "owner");
        return jdbc.update("""
                INSERT INTO monitoring_run_leases (name, owner, acquired_at, expires_at)
                VALUES (?, ?, CURRENT_TIMESTAMP,
                        CURRENT_TIMESTAMP + CAST(? AS bigint) * INTERVAL '1 millisecond')
                ON CONFLICT (name) DO UPDATE
                   SET owner = EXCLUDED.owner,
                       acquired_at = EXCLUDED.acquired_at,
                       expires_at = EXCLUDED.expires_at
                 WHERE monitoring_run_leases.expires_at <= CURRENT_TIMESTAMP
                """, NAME, owner, ttl.toMillis()) == 1;
    }

    boolean renew(UUID owner) {
        Objects.requireNonNull(owner, "owner");
        return jdbc.update("""
                UPDATE monitoring_run_leases
                   SET expires_at = CURRENT_TIMESTAMP
                           + CAST(? AS bigint) * INTERVAL '1 millisecond'
                 WHERE name = ? AND owner = ?
                   AND expires_at > CURRENT_TIMESTAMP
                """, ttl.toMillis(), NAME, owner) == 1;
    }

    void release(UUID owner) {
        Objects.requireNonNull(owner, "owner");
        jdbc.update("DELETE FROM monitoring_run_leases WHERE name = ? AND owner = ?", NAME, owner);
    }
}
