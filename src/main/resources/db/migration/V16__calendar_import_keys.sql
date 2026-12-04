ALTER TABLE calendar_event ADD COLUMN source_key text;
CREATE UNIQUE INDEX calendar_event_import_key_idx
    ON calendar_event (house_id, created_by, source, source_key)
    WHERE source_key IS NOT NULL;
