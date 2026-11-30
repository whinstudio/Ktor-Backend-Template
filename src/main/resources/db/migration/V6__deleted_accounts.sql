-- Sign-in identities of accounts deleted with DELETE /api/v1/me: the SHA-256 of "provider:subject" (never the subject
-- itself, nor a user id, email or name) and when the account went (epoch milliseconds). A token of that identity from a
-- sign-in before then gets 401 ACCOUNT_DELETED instead of a new, empty account; a later sign-in removes the row.
CREATE TABLE deleted_identities (
    identity_hash  TEXT PRIMARY KEY,
    deleted_at     BIGINT NOT NULL
);
