-- =============================================================================
-- Ru-Beacon Database Schema (Flyway V3: Beta Funnel, Chat Relay, Discord Panels)
-- Target: PostgreSQL 16
-- =============================================================================

CREATE TABLE IF NOT EXISTS funnel_events (
    id VARCHAR(64) PRIMARY KEY,
    session_id VARCHAR(64) NOT NULL,
    stage VARCHAR(32) NOT NULL CHECK (
        stage IN (
            'LANDING_VIEW',
            'DEMO_INTERACT',
            'LOGIN_SUCCESS',
            'ONBOARDING_COMPLETE',
            'FIRST_HEARTBEAT',
            'FIRST_WORKFLOW_ACTIVE'
        )
    ),
    tenant_id VARCHAR(64) REFERENCES tenants(id) ON DELETE SET NULL,
    metadata JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_funnel_events_stage_created ON funnel_events(stage, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_funnel_events_session_id ON funnel_events(session_id);

CREATE TABLE IF NOT EXISTS chat_relay_configs (
    tenant_id VARCHAR(64) PRIMARY KEY REFERENCES tenants(id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    discord_channel_id VARCHAR(32),
    mc_format VARCHAR(128) NOT NULL DEFAULT '[Discord] {author}: {message}',
    discord_format VARCHAR(128) NOT NULL DEFAULT '**[{author}]** {message}',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS discord_panels (
    id VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    channel_id VARCHAR(32) NOT NULL,
    message_id VARCHAR(32),
    title VARCHAR(256) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    embed_color INT NOT NULL DEFAULT 5793266,
    buttons JSONB NOT NULL DEFAULT '[]'::jsonb,
    modal_schema JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_discord_panels_tenant_id ON discord_panels(tenant_id, created_at DESC);
