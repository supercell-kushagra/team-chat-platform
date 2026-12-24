-- attachment module: files sent with messages (PRD 3.8, ARCHITECTURE §10). The bytes are in the object
-- store; this table says who may read them and which ones may be deleted.

CREATE TABLE attachment (
    id              UUID         NOT NULL,
    uploader_id     UUID         NOT NULL REFERENCES app_user (id),
    -- No ON DELETE CASCADE here or on message_id: a row that vanished would leave its file in the
    -- store with nothing pointing to it. Whoever deletes a conversation must first remove its files.
    conversation_id UUID         NOT NULL REFERENCES conversation (id),
    -- NULL until the message is sent.
    message_id      UUID REFERENCES message (id),
    -- Place within the message, from 0. The unique index and this range allow at most 4 (PRD 3.8).
    position        SMALLINT,
    object_key      VARCHAR(200) NOT NULL,
    file_name       VARCHAR(200) NOT NULL,
    -- Read from the file's own bytes, never the type the browser claimed.
    content_type    VARCHAR(50)  NOT NULL,
    size_bytes      BIGINT       NOT NULL,
    created_at      TIMESTAMPTZ  NOT NULL,
    -- Set when the file is no longer wanted. From then on nobody can open or send it, and the
    -- clean-up job deletes the object and then this row.
    removed_at      TIMESTAMPTZ,
    CONSTRAINT attachment_pk PRIMARY KEY (id),
    CONSTRAINT attachment_type_ck CHECK (content_type IN
        ('image/png', 'image/jpeg', 'image/webp', 'image/gif', 'application/pdf')),
    CONSTRAINT attachment_size_ck CHECK (size_bytes BETWEEN 1 AND 5242880),
    CONSTRAINT attachment_position_ck CHECK (
        (message_id IS NULL AND position IS NULL) OR (message_id IS NOT NULL AND position BETWEEN 0 AND 3))
);

-- Loads a page of messages' files, and allows each place in a message once.
CREATE UNIQUE INDEX attachment_message_position_ux ON attachment (message_id, position) WHERE message_id IS NOT NULL;

-- The clean-up job's two questions. Both indexes stay tiny: they hold only what is waiting.
CREATE INDEX attachment_unsent_ix ON attachment (created_at) WHERE message_id IS NULL AND removed_at IS NULL;
CREATE INDEX attachment_removed_ix ON attachment (removed_at) WHERE removed_at IS NOT NULL;
