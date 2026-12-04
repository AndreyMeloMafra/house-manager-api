CREATE TABLE calendar_event (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    created_by uuid NOT NULL REFERENCES app_user(id),
    title text NOT NULL CHECK (length(title) > 0),
    kind text,
    visibility text NOT NULL CHECK (visibility IN ('PERSONAL', 'HOUSEHOLD')),
    source text NOT NULL DEFAULT 'MANUAL' CHECK (source IN ('MANUAL', 'GOOGLE', 'MICROSOFT', 'ICAL')),
    all_day boolean NOT NULL DEFAULT false,
    starts_at timestamptz,
    ends_at timestamptz,
    starts_on date,
    ends_on_exclusive date,
    UNIQUE (house_id, id),
    CHECK (
        (all_day AND starts_at IS NULL AND ends_at IS NULL AND starts_on IS NOT NULL
            AND ends_on_exclusive IS NOT NULL AND starts_on < ends_on_exclusive)
        OR (NOT all_day AND starts_at IS NOT NULL AND ends_at IS NOT NULL AND starts_at < ends_at
            AND starts_on IS NULL AND ends_on_exclusive IS NULL)
    )
);

CREATE INDEX calendar_event_house_start_idx ON calendar_event (house_id, starts_at);
CREATE INDEX calendar_event_house_day_idx ON calendar_event (house_id, starts_on) WHERE all_day;

CREATE TABLE calendar_event_participant (
    house_id uuid NOT NULL,
    event_id uuid NOT NULL,
    user_id uuid NOT NULL,
    PRIMARY KEY (event_id, user_id),
    FOREIGN KEY (house_id, event_id) REFERENCES calendar_event(house_id, id) ON DELETE CASCADE,
    FOREIGN KEY (house_id, user_id) REFERENCES house_membership(house_id, user_id) ON DELETE CASCADE
);
CREATE INDEX calendar_participant_membership_idx ON calendar_event_participant (house_id, user_id);
