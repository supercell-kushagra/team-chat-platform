-- demo module: each visitor's private sample workspace (PRD 3.10, ARCHITECTURE §19).

CREATE TABLE demo_workspace (
    workspace_id    UUID        NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    -- After this the clean-up job deletes the workspace and its accounts.
    ends_at         TIMESTAMPTZ NOT NULL,
    -- How often a sample teammate has answered the visitor. They stop at 30.
    answers         INTEGER     NOT NULL DEFAULT 0,
    -- SHA-256 of the token in the link for a second browser, hex. NULL until the visitor creates one.
    join_token_hash CHAR(64),
    -- When someone first used that link. From then on two people are chatting, and the script is over.
    joined_at       TIMESTAMPTZ,
    CONSTRAINT demo_workspace_pk PRIMARY KEY (workspace_id)
);

CREATE INDEX demo_workspace_ends_ix ON demo_workspace (ends_at);
CREATE UNIQUE INDEX demo_workspace_join_token_ux ON demo_workspace (join_token_hash);

-- The accounts of a demo, and who each of them plays. The members of the workspace aren't enough: the
-- visitor can remove a teammate, whose account must still be deleted at the end.
CREATE TABLE demo_person (
    user_id      UUID        NOT NULL REFERENCES app_user (id),
    workspace_id UUID        NOT NULL REFERENCES demo_workspace (workspace_id) ON DELETE CASCADE,
    person       VARCHAR(20) NOT NULL,
    CONSTRAINT demo_person_pk PRIMARY KEY (user_id),
    CONSTRAINT demo_person_plays_once_uq UNIQUE (workspace_id, person)
);

-- What the sample teammates do next. A row is deleted together with doing it.
CREATE TABLE demo_event (
    id              UUID        NOT NULL,
    workspace_id    UUID        NOT NULL REFERENCES demo_workspace (workspace_id) ON DELETE CASCADE,
    due_at          TIMESTAMPTZ NOT NULL,
    user_id         UUID        NOT NULL REFERENCES app_user (id),
    conversation_id UUID        NOT NULL REFERENCES conversation (id) ON DELETE CASCADE,
    -- The message to post. NULL means "is typing".
    body            VARCHAR(4000),
    CONSTRAINT demo_event_pk PRIMARY KEY (id)
);

-- "What is due?" is asked every second; "what comes before it in this demo?" with it.
CREATE INDEX demo_event_due_ix ON demo_event (due_at);
CREATE INDEX demo_event_workspace_ix ON demo_event (workspace_id, due_at);
