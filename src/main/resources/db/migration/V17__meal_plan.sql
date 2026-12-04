CREATE TABLE meal_plan (
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    date date NOT NULL,
    meal_type text NOT NULL CHECK (meal_type IN ('BREAKFAST', 'LUNCH', 'SNACK', 'DINNER', 'OTHER')),
    description text,
    PRIMARY KEY (house_id, date, meal_type)
);
