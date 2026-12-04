ALTER TABLE maintenance_outbox
    ADD COLUMN event_type text NOT NULL DEFAULT 'maintenance.case.created'
    CHECK (event_type IN ('maintenance.case.created', 'maintenance.case.updated'));
