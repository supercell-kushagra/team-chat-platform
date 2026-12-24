-- workspace module: workspaces, members and invite links (ARCHITECTURE §4).

CREATE TABLE workspace (
    id         UUID         NOT NULL,
    name       VARCHAR(80)  NOT NULL,
    owner_id   UUID         NOT NULL REFERENCES app_user (id),
    -- A demo workspace (PRD 3.10), deleted by the demo clean-up job.
    is_demo    BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ  NOT NULL,
    CONSTRAINT workspace_pk PRIMARY KEY (id),
    CONSTRAINT workspace_name_ck CHECK (char_length(btrim(name)) BETWEEN 1 AND 80)
);

CREATE INDEX workspace_owner_ix ON workspace (owner_id, created_at);

CREATE TABLE workspace_member (
    workspace_id UUID        NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    user_id      UUID        NOT NULL REFERENCES app_user (id),
    role         VARCHAR(10) NOT NULL,
    joined_at    TIMESTAMPTZ NOT NULL,
    CONSTRAINT workspace_member_pk PRIMARY KEY (workspace_id, user_id),
    CONSTRAINT workspace_member_role_ck CHECK (role IN ('OWNER', 'MEMBER'))
);

-- "My workspaces" looks members up by user.
CREATE INDEX workspace_member_user_ix ON workspace_member (user_id);

-- Exactly one owner per workspace in the MVP (PRD 2): a second OWNER row is refused by the database.
CREATE UNIQUE INDEX workspace_member_one_owner_ux ON workspace_member (workspace_id) WHERE role = 'OWNER';

CREATE TABLE invite (
    id           UUID        NOT NULL,
    workspace_id UUID        NOT NULL REFERENCES workspace (id) ON DELETE CASCADE,
    -- SHA-256 of the token, hex. The token itself is shown once and never stored, so a database
    -- leak does not leak working invite links (ARCHITECTURE §4).
    token_hash   CHAR(64)    NOT NULL,
    created_by   UUID        NOT NULL REFERENCES app_user (id),
    created_at   TIMESTAMPTZ NOT NULL,
    expires_at   TIMESTAMPTZ NOT NULL,
    revoked_at   TIMESTAMPTZ,
    CONSTRAINT invite_pk PRIMARY KEY (id),
    CONSTRAINT invite_expiry_ck CHECK (expires_at > created_at)
);

CREATE UNIQUE INDEX invite_token_hash_ux ON invite (token_hash);
CREATE INDEX invite_workspace_ix ON invite (workspace_id, created_at);
