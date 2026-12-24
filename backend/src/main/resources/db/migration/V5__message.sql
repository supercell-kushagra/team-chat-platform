-- messaging module: messages (ARCHITECTURE §4, §5).

CREATE TABLE message (
    id                UUID          NOT NULL,
    conversation_id   UUID          NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    -- Display order: 1, 2, 3... per conversation, no gaps.
    seq               BIGINT        NOT NULL,
    -- Number of this message's latest change (send, edit or delete): the catch-up cursor.
    change_seq        BIGINT        NOT NULL,
    sender_id         UUID          NOT NULL REFERENCES app_user (id),
    -- Chosen by the client before the first attempt, so a retry can be recognised (PRD 5.2).
    client_message_id UUID          NOT NULL,
    -- NULL once deleted: the text is removed from storage, not hidden (PRD 3.5).
    body              VARCHAR(4000),
    created_at        TIMESTAMPTZ   NOT NULL,
    edited_at         TIMESTAMPTZ,
    deleted_at        TIMESTAMPTZ,
    CONSTRAINT message_pk PRIMARY KEY (id),
    CONSTRAINT message_seq_ck CHECK (seq > 0 AND change_seq >= seq),
    CONSTRAINT message_body_ck CHECK ((deleted_at IS NULL) = (body IS NOT NULL)),
    CONSTRAINT message_body_length_ck CHECK (body IS NULL OR char_length(body) BETWEEN 1 AND 4000)
);

-- No two messages share a number in one conversation. History pages walk this index (keyset pagination).
CREATE UNIQUE INDEX message_seq_ux ON message (conversation_id, seq);

-- Each change number is used once per conversation. Catch-up walks this index (step 3).
CREATE UNIQUE INDEX message_change_seq_ux ON message (conversation_id, change_seq);

-- The database backstop for de-duplication (ARCHITECTURE §5).
CREATE UNIQUE INDEX message_client_id_ux ON message (sender_id, client_message_id);
