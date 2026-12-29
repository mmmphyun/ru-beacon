-- =============================================================================
-- Ru-Beacon Database Schema (Flyway V4: Beta Feedback & AI Triage Readiness)
-- Target: PostgreSQL 16
-- =============================================================================

CREATE TABLE IF NOT EXISTS beta_feedback (
    id VARCHAR(64) PRIMARY KEY,
    discord_user_id VARCHAR(32) NOT NULL,
    username VARCHAR(64) NOT NULL,
    tenant_id VARCHAR(64) REFERENCES tenants(id) ON DELETE SET NULL,
    category VARCHAR(16) NOT NULL CHECK (category IN ('BUG', 'FEATURE', 'UX', 'GENERAL')),
    message TEXT NOT NULL,
    page_url VARCHAR(256),
    content_hash VARCHAR(64) NOT NULL,
    delivery_status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (delivery_status IN ('PENDING', 'DELIVERED', 'LOGGED_ONLY', 'FAILED')),
    discord_message_id VARCHAR(32),
    triage_status VARCHAR(16) NOT NULL DEFAULT 'NEW'
        CHECK (triage_status IN ('NEW', 'TRIAGED', 'RESOLVED', 'SPAM')),
    triage_metadata JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_beta_feedback_triage_created
    ON beta_feedback(triage_status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_beta_feedback_user_hash_created
    ON beta_feedback(discord_user_id, content_hash, created_at DESC);
