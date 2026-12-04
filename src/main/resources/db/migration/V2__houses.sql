CREATE TABLE house (
    id uuid PRIMARY KEY,
    name text NOT NULL CHECK (length(name) > 0),
    street text,
    number text,
    complement text,
    street_key text,
    number_key text,
    complement_key text NOT NULL,
    created_by_user_id uuid NOT NULL REFERENCES app_user(id),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE house_membership (
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    user_id uuid NOT NULL REFERENCES app_user(id),
    role text NOT NULL CHECK (role IN ('CREATOR_RESIDENT', 'RESIDENT', 'CHILD_RESIDENT', 'VISITOR')),
    created_by_user_id uuid NOT NULL REFERENCES app_user(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (house_id, user_id)
);

CREATE INDEX house_membership_user_idx ON house_membership (user_id, house_id);
