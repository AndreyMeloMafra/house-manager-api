CREATE TABLE maintenance_case (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    created_by uuid NOT NULL REFERENCES app_user(id),
    title text NOT NULL CHECK (length(title) > 0),
    description text,
    location text,
    responsible_id uuid,
    planned_on date,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'COMPLETED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (house_id, responsible_id) REFERENCES house_membership(house_id, user_id)
        ON DELETE SET NULL (responsible_id)
);

CREATE INDEX maintenance_case_house_idx ON maintenance_case (house_id, created_at DESC, id);

CREATE TABLE maintenance_outbox (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    case_id uuid NOT NULL REFERENCES maintenance_case(id) ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX maintenance_outbox_pending_idx ON maintenance_outbox (created_at, id) WHERE published_at IS NULL;
