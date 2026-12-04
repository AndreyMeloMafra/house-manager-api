CREATE TABLE shopping_item (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    created_by_user_id uuid NOT NULL REFERENCES app_user(id),
    name text NOT NULL CHECK (length(name) > 0),
    quantity numeric CHECK (quantity > 0),
    unit text,
    category text,
    priority text CHECK (priority IN ('LOW', 'MEDIUM', 'HIGH')),
    recurring boolean NOT NULL,
    replenishment_days integer,
    estimated_amount_minor bigint CHECK (estimated_amount_minor >= 0),
    notes text,
    status text NOT NULL DEFAULT 'TO_BUY' CHECK (status IN ('TO_BUY', 'PURCHASED')),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    CHECK ((recurring AND replenishment_days IS NOT NULL AND replenishment_days > 0)
        OR (NOT recurring AND replenishment_days IS NULL))
);

CREATE INDEX shopping_item_house_status_idx ON shopping_item (house_id, status, created_at, id);
