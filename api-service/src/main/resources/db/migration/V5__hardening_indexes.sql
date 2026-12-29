-- Phase 4.5 [H-09]: 미사용 GIN 인덱스 2종 삭제 및 핫 쿼리 인덱스 3종 추가
DROP INDEX IF EXISTS idx_audit_logs_details_gin;
DROP INDEX IF EXISTS idx_workflow_versions_definition_gin;

CREATE INDEX IF NOT EXISTS idx_audit_logs_created_at
    ON audit_logs (created_at DESC);

CREATE INDEX IF NOT EXISTS idx_funnel_events_created_at
    ON funnel_events (created_at DESC);

CREATE INDEX IF NOT EXISTS idx_minecraft_instances_online
    ON minecraft_instances (status)
    WHERE status = 'ONLINE';
