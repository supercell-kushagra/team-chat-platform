-- conversation module: channels, direct messages and their members (ARCHITECTURE §4, §5).

CREATE TABLE conversation (
    id               UUID        NOT NULL,
    workspace_id     UUID        NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    kind             VARCHAR(10) NOT NULL,
    -- Channels only: lower-case, 1-40 characters (PRD 3.3).
    name             VARCHAR(40),
    is_private       BOOLEAN     NOT NULL DEFAULT FALSE,
    -- The workspace's #general channel: every member is in it, and it can't be left or archived.
    is_default       BOOLEAN     NOT NULL DEFAULT FALSE,
    archived_at      TIMESTAMPTZ,
    -- The two counters (ARCHITECTURE §5). Changed only under this row's lock, in the send transaction.
    last_message_seq BIGINT      NOT NULL DEFAULT 0,
    last_change_seq  BIGINT      NOT NULL DEFAULT 0,
    -- DMs only: the two users, ordered so that a pair has exactly one row.
    dm_user_low      UUID REFERENCES app_user (id),
    dm_user_high     UUID REFERENCES app_user (id),
    created_by       UUID        NOT NULL REFERENCES app_user (id),
    created_at       TIMESTAMPTZ NOT NULL,
    CONSTRAINT conversation_pk PRIMARY KEY (id),
    CONSTRAINT conversation_kind_ck CHECK (kind IN ('CHANNEL', 'DM')),
    CONSTRAINT conversation_counters_ck CHECK (last_message_seq >= 0 AND last_change_seq >= last_message_seq),
    CONSTRAINT conversation_shape_ck CHECK (
        (kind = 'CHANNEL'
            AND name ~ '^[a-z0-9][a-z0-9_-]{0,39}$'
            AND dm_user_low IS NULL AND dm_user_high IS NULL)
        OR
        (kind = 'DM'
            AND name IS NULL AND NOT is_private AND NOT is_default AND archived_at IS NULL
            AND dm_user_low IS NOT NULL AND dm_user_high IS NOT NULL
            AND dm_user_low < dm_user_high))
);

-- Channel names are unique within a workspace (PRD 3.3).
CREATE UNIQUE INDEX conversation_channel_name_ux ON conversation (workspace_id, name) WHERE kind = 'CHANNEL';

-- One DM per pair of users per workspace. Opening a DM is INSERT ... ON CONFLICT DO NOTHING on this index.
CREATE UNIQUE INDEX conversation_dm_pair_ux ON conversation (workspace_id, dm_user_low, dm_user_high) WHERE kind = 'DM';

-- One #general per workspace.
CREATE UNIQUE INDEX conversation_one_default_ux ON conversation (workspace_id) WHERE is_default;

CREATE TABLE conversation_member (
    conversation_id UUID        NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    user_id         UUID        NOT NULL REFERENCES app_user (id),
    -- Highest message number this member has read (ARCHITECTURE §7). Only ever moves forward.
    last_read_seq   BIGINT      NOT NULL DEFAULT 0,
    joined_at       TIMESTAMPTZ NOT NULL,
    CONSTRAINT conversation_member_pk PRIMARY KEY (conversation_id, user_id),
    CONSTRAINT conversation_member_read_ck CHECK (last_read_seq >= 0)
);

-- The sidebar and member removal look memberships up by user.
CREATE INDEX conversation_member_user_ix ON conversation_member (user_id);
