-- identity module: sign-in accounts (ARCHITECTURE §4).

CREATE TABLE app_user (
    id            UUID         NOT NULL,
    email         VARCHAR(320) NOT NULL,
    password_hash VARCHAR(200) NOT NULL,
    display_name  VARCHAR(100) NOT NULL,
    -- A sample teammate inside a demo workspace (PRD 3.10).
    is_demo       BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ  NOT NULL,
    CONSTRAINT app_user_pk PRIMARY KEY (id),
    -- Emails are stored lower-cased by the application; the check makes that a database guarantee.
    CONSTRAINT app_user_email_lower_ck CHECK (email = lower(email))
);

CREATE UNIQUE INDEX app_user_email_ux ON app_user (email);
