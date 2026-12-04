ALTER TABLE house ADD COLUMN time_zone text NOT NULL DEFAULT 'America/Fortaleza';

ALTER TABLE shopping_item
    ADD COLUMN last_purchased_at timestamptz,
    ADD COLUMN replenishes_at timestamptz,
    ADD CHECK (replenishes_at IS NULL OR (recurring AND status = 'PURCHASED'
        AND last_purchased_at IS NOT NULL AND replenishes_at > last_purchased_at));

CREATE INDEX shopping_item_due_idx ON shopping_item (replenishes_at, house_id)
    WHERE status = 'PURCHASED' AND replenishes_at IS NOT NULL;

CREATE TABLE shopping_replenishment_outbox (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    house_id uuid NOT NULL,
    item_id uuid NOT NULL,
    version bigint NOT NULL,
    published_at timestamptz
);

CREATE INDEX shopping_replenishment_pending_idx ON shopping_replenishment_outbox (id)
    WHERE published_at IS NULL;
