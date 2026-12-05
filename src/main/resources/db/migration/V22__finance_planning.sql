CREATE TABLE finance_series (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    frequency text NOT NULL CHECK (frequency IN ('WEEKLY','MONTHLY')),
    starts_on date NOT NULL,
    ends_on date,
    draft jsonb NOT NULL,
    CHECK (ends_on IS NULL OR ends_on >= starts_on)
);
ALTER TABLE finance_expense
    ADD COLUMN tags text NOT NULL DEFAULT '',
    ADD COLUMN installment_group uuid,
    ADD COLUMN installment_index integer,
    ADD COLUMN installment_count integer,
    ADD COLUMN series_id uuid REFERENCES finance_series(id) ON DELETE SET NULL,
    ADD COLUMN series_date date;
CREATE UNIQUE INDEX finance_expense_series_occurrence ON finance_expense(series_id, series_date) WHERE series_id IS NOT NULL;
CREATE UNIQUE INDEX finance_expense_installment ON finance_expense(installment_group, installment_index) WHERE installment_group IS NOT NULL;

CREATE TABLE finance_budget (
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    month_start date NOT NULL,
    category text NOT NULL,
    limit_minor bigint NOT NULL CHECK (limit_minor >= 0),
    PRIMARY KEY (house_id, month_start, category)
);

CREATE TABLE finance_receipt (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL,
    expense_id uuid NOT NULL,
    mime text NOT NULL,
    content bytea NOT NULL,
    FOREIGN KEY (house_id, expense_id) REFERENCES finance_expense(house_id, id) ON DELETE CASCADE
);
CREATE INDEX finance_receipt_expense_idx ON finance_receipt(house_id, expense_id);
