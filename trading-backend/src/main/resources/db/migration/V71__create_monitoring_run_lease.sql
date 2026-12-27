-- 상시 모니터링 사이클의 다중 인스턴스 동시 실행을 막는 리스입니다.
-- market_event_ingestion_leases / prediction_evaluation_leases 와 동일한 단일 행 리스 패턴을
-- 그대로 따릅니다(name PK, owner UUID, 만료 시각 기반 선점).
CREATE TABLE monitoring_run_leases (
    name VARCHAR(40) PRIMARY KEY,
    owner UUID NOT NULL,
    acquired_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT ck_monitoring_run_lease_window CHECK (expires_at > acquired_at)
);
