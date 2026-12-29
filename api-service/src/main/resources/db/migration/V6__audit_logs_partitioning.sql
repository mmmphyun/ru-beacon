-- Phase 4.5 [M-01b]: audit_logs 시계열 월별 RANGE 파티셔닝 전환
-- PostgreSQL 16 파티션 테이블 제약상 파티션 키(created_at)를 PRIMARY KEY에 포함함.

DROP INDEX IF EXISTS idx_audit_logs_tenant_created;
DROP INDEX IF EXISTS idx_audit_logs_correlation_id;
DROP INDEX IF EXISTS idx_audit_logs_created_at;

ALTER TABLE audit_logs RENAME TO audit_logs_legacy;
ALTER TABLE audit_logs_legacy RENAME CONSTRAINT audit_logs_pkey TO audit_logs_legacy_pkey;

CREATE TABLE audit_logs (
    id VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    correlation_id VARCHAR(64) NOT NULL,
    actor_type VARCHAR(32) NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    action VARCHAR(64) NOT NULL,
    target_type VARCHAR(32),
    target_id VARCHAR(64),
    status VARCHAR(20) NOT NULL CHECK (status IN ('SUCCESS', 'FAILURE', 'PARTIAL_FAILURE')),
    details JSONB NOT NULL DEFAULT '{}'::jsonb,
    ip_address INET,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id, created_at)
) PARTITION BY RANGE (created_at);

CREATE INDEX idx_audit_logs_tenant_created ON audit_logs (tenant_id, created_at DESC);
CREATE INDEX idx_audit_logs_correlation_id ON audit_logs (correlation_id);
CREATE INDEX idx_audit_logs_created_at ON audit_logs (created_at DESC);

CREATE TABLE IF NOT EXISTS audit_logs_default PARTITION OF audit_logs DEFAULT;

CREATE OR REPLACE FUNCTION ensure_audit_log_partitions(months_ahead INT DEFAULT 3)
RETURNS VOID AS $$
DECLARE
    i INT;
    month_start TIMESTAMPTZ;
    month_end TIMESTAMPTZ;
    part_name TEXT;
BEGIN
    FOR i IN 0..GREATEST(months_ahead, 0) LOOP
        month_start := date_trunc('month', timezone('UTC', now()) + make_interval(months => i)) AT TIME ZONE 'UTC';
        month_end := (date_trunc('month', timezone('UTC', now()) + make_interval(months => i + 1))) AT TIME ZONE 'UTC';
        part_name := 'audit_logs_' || to_char(month_start AT TIME ZONE 'UTC', 'YYYY_MM');
        IF to_regclass(part_name) IS NULL THEN
            EXECUTE format(
                'CREATE TABLE %I PARTITION OF audit_logs FOR VALUES FROM (%L) TO (%L)',
                part_name,
                month_start,
                month_end
            );
        END IF;
    END LOOP;
END;
$$ LANGUAGE plpgsql;

SELECT ensure_audit_log_partitions(3);

INSERT INTO audit_logs (
    id, tenant_id, correlation_id, actor_type, actor_id,
    action, target_type, target_id, status, details, ip_address, created_at
)
SELECT
    id, tenant_id, correlation_id, actor_type, actor_id,
    action, target_type, target_id, status, details, ip_address, created_at
FROM audit_logs_legacy;

DROP TABLE audit_logs_legacy;
