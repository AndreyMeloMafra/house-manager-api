ALTER TABLE app_user ADD COLUMN display_name text;
ALTER TABLE app_user ADD COLUMN verified_email text;
CREATE INDEX app_user_verified_email_idx ON app_user (verified_email) WHERE verified_email IS NOT NULL;

CREATE TABLE house_invitation (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    recipient_email text NOT NULL,
    role text NOT NULL CHECK (role IN ('RESIDENT', 'CHILD_RESIDENT', 'VISITOR')),
    status text NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED', 'EXPIRED', 'SUPERSEDED')),
    expires_at timestamptz NOT NULL,
    created_by_user_id uuid NOT NULL REFERENCES app_user(id),
    accepted_by_user_id uuid REFERENCES app_user(id),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX house_invitation_pending_idx ON house_invitation (house_id, recipient_email)
    WHERE status = 'PENDING';
