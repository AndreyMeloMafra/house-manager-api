CREATE TABLE dashboard_preference (
    house_id uuid NOT NULL,
    user_id uuid NOT NULL,
    card_order text NOT NULL,
    PRIMARY KEY (house_id, user_id),
    FOREIGN KEY (house_id, user_id) REFERENCES house_membership(house_id, user_id) ON DELETE CASCADE
);
