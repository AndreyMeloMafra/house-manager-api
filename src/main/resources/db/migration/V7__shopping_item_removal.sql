ALTER TABLE shopping_replenishment_outbox RENAME TO shopping_item_outbox;
ALTER INDEX shopping_replenishment_pending_idx RENAME TO shopping_item_outbox_pending_idx;

ALTER TABLE shopping_item_outbox
    ADD COLUMN event_type text NOT NULL DEFAULT 'shopping.item.replenished',
    ADD CHECK (event_type IN ('shopping.item.replenished', 'shopping.item.deleted'));
