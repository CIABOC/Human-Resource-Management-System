-- =====================================================================================================
-- Spec v2.1 REQ 8.6 / 8.7: per-channel publishing history. Every post, retry, update and withdrawal attempt is kept
-- with its outcome, so the Publisher sees what happened on each channel and when (the audit log holds the same events).
-- =====================================================================================================
CREATE TABLE rec_publication_event (
    id             BIGSERIAL PRIMARY KEY,
    version        BIGINT,
    created_at     TIMESTAMPTZ,
    created_by     VARCHAR(100),
    updated_at     TIMESTAMPTZ,
    updated_by     VARCHAR(100),
    publication_id BIGINT        NOT NULL REFERENCES rec_publication (id),
    post_id        BIGINT REFERENCES rec_publication_post (id),
    channel        VARCHAR(30),
    action         VARCHAR(20)   NOT NULL CHECK (action IN ('PUBLISH', 'RETRY', 'UPDATE', 'WITHDRAW')),
    outcome        VARCHAR(20)   NOT NULL CHECK (outcome IN ('SUCCESS', 'SIMULATED', 'FAILED', 'MANUAL', 'SKIPPED')),
    detail         VARCHAR(1000),
    post_url       VARCHAR(500),
    actor          VARCHAR(100)  NOT NULL,
    occurred_at    TIMESTAMPTZ   NOT NULL
);
CREATE INDEX ix_rec_publication_event_pub ON rec_publication_event (publication_id, occurred_at);

-- Closing date changes and content updates after publication (REQ 8.7).
ALTER TABLE rec_publication ADD COLUMN updated_reason VARCHAR(1000);
ALTER TABLE rec_publication_post ADD COLUMN updated_at_channel TIMESTAMPTZ;

INSERT INTO system_setting (setting_key, setting_value, category, value_type, description) VALUES
 ('publish.timeout-seconds', '20', 'RECRUITMENT', 'INT', 'Time allowed for one channel to accept a post before it is recorded as failed (REQ 8.6)')
ON CONFLICT (setting_key) DO NOTHING;
