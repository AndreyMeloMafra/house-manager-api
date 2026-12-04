CREATE TABLE finance_expense (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    created_by uuid NOT NULL REFERENCES app_user(id),
    description text NOT NULL CHECK (length(description) > 0),
    kind text NOT NULL CHECK (kind IN ('FIXED', 'VARIABLE')),
    category text NOT NULL CHECK (length(category) > 0),
    responsible_id uuid NOT NULL REFERENCES app_user(id),
    shared boolean NOT NULL,
    amount_minor bigint NOT NULL CHECK (amount_minor >= 0),
    due_on date,
    paid_on date,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (house_id, id)
);

CREATE INDEX finance_expense_house_due_idx ON finance_expense (house_id, due_on);

CREATE TABLE finance_expense_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    house_id uuid NOT NULL,
    expense_id uuid NOT NULL,
    actor_id uuid NOT NULL REFERENCES app_user(id),
    action text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (house_id, expense_id) REFERENCES finance_expense(house_id, id) ON DELETE CASCADE
);
