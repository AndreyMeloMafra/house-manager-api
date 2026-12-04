CREATE TABLE app_user (
    id uuid PRIMARY KEY,
    issuer text NOT NULL,
    subject text NOT NULL,
    CONSTRAINT app_user_oidc_identity UNIQUE (issuer, subject)
);
