package br.com.housemanager.shopping;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class ShoppingReplenishment {
    private final JdbcClient jdbc;

    ShoppingReplenishment(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void returnDueItems(UUID houseId) {
        jdbc.sql("""
                WITH returned AS (
                    UPDATE shopping_item
                    SET status = 'TO_BUY', replenishes_at = NULL, version = version + 1
                    WHERE status = 'PURCHASED' AND replenishes_at <= statement_timestamp()
                    AND (CAST(:house AS uuid) IS NULL OR house_id = :house)
                    RETURNING house_id, id, version
                )
                INSERT INTO shopping_replenishment_outbox (house_id, item_id, version)
                SELECT house_id, id, version FROM returned
                """).param("house", houseId).update();
    }
}
