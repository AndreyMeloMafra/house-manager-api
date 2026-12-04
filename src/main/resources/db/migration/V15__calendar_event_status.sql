ALTER TABLE calendar_event
    ADD COLUMN status text NOT NULL DEFAULT 'SCHEDULED'
    CHECK (status IN ('SCHEDULED', 'CANCELLED')),
    ADD COLUMN recurrence_frequency text
    CHECK (recurrence_frequency IN ('DAILY', 'WEEKLY', 'MONTHLY'));
