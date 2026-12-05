CREATE TABLE house_activity (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    actor uuid NOT NULL REFERENCES app_user(id),
    entity text NOT NULL,
    action text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX house_activity_house_idx ON house_activity(house_id, id DESC);
CREATE INDEX house_activity_retention_idx ON house_activity(occurred_at);
