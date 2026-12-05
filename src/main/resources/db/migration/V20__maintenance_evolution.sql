ALTER TABLE maintenance_case
    ADD COLUMN repeat_days integer CHECK (repeat_days BETWEEN 1 AND 3650),
    ADD COLUMN predecessor_id uuid UNIQUE REFERENCES maintenance_case(id) ON DELETE SET NULL,
    ADD CONSTRAINT maintenance_repeat_date CHECK (repeat_days IS NULL OR planned_on IS NOT NULL);

CREATE TABLE maintenance_status_change (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id uuid NOT NULL REFERENCES maintenance_case(id) ON DELETE CASCADE,
    actor uuid REFERENCES app_user(id),
    previous_status text,
    status text NOT NULL,
    reason text,
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX maintenance_status_case_idx ON maintenance_status_change(case_id, id);
INSERT INTO maintenance_status_change(case_id, actor, status, occurred_at)
SELECT id, created_by, 'OPEN', created_at FROM maintenance_case;
INSERT INTO maintenance_status_change(case_id, status)
SELECT id, status FROM maintenance_case WHERE status <> 'OPEN';

CREATE TABLE maintenance_quote (
    id uuid PRIMARY KEY,
    case_id uuid NOT NULL REFERENCES maintenance_case(id) ON DELETE CASCADE,
    provider text NOT NULL,
    phone text NOT NULL,
    total_minor bigint NOT NULL CHECK (total_minor >= 0),
    items jsonb NOT NULL DEFAULT '[]'
);
CREATE INDEX maintenance_quote_case_idx ON maintenance_quote(case_id, id);

CREATE TABLE maintenance_image (
    id uuid PRIMARY KEY,
    case_id uuid NOT NULL REFERENCES maintenance_case(id) ON DELETE CASCADE,
    mime text NOT NULL,
    content bytea NOT NULL
);
CREATE INDEX maintenance_image_case_idx ON maintenance_image(case_id, id);
