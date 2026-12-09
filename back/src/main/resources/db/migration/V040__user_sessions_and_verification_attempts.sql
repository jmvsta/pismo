CREATE TABLE user_sessions (
    token      VARCHAR(255) PRIMARY KEY,
    user_id    UUID         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ  NOT NULL
);

CREATE INDEX user_sessions_user_idx ON user_sessions (user_id);

INSERT INTO user_sessions (token, user_id, expires_at)
SELECT auth_token, id, auth_token_expires_at
FROM users
WHERE auth_token IS NOT NULL AND auth_token_expires_at > now();

ALTER TABLE users ADD COLUMN email_verification_attempts SMALLINT NOT NULL DEFAULT 0;
