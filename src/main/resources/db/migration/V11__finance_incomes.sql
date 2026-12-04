CREATE TABLE finance_income (
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    month_start date NOT NULL CHECK (EXTRACT(DAY FROM month_start) = 1),
    user_id uuid NOT NULL REFERENCES app_user(id),
    amount_minor bigint NOT NULL CHECK (amount_minor >= 0),
    PRIMARY KEY (house_id, month_start, user_id)
);
