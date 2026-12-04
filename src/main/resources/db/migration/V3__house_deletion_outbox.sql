CREATE TABLE house_deletion_outbox (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL,
    version bigint NOT NULL,
    audience text[] NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz
);

CREATE INDEX house_deletion_outbox_pending_idx
    ON house_deletion_outbox (created_at, id) WHERE published_at IS NULL;
