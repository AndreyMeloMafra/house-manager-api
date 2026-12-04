package br.com.housemanager.shopping;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.shopping.scheduler-enabled", matchIfMissing = true)
class ShoppingReplenishmentDispatcher {
    private final JdbcClient jdbc;
    private final ShoppingReplenishment replenishment;
    private final ApplicationEventPublisher publisher;

    ShoppingReplenishmentDispatcher(JdbcClient jdbc, ShoppingReplenishment replenishment, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.replenishment = replenishment;
        this.publisher = publisher;
    }

    @Transactional
    @Scheduled(fixedDelayString = "${app.shopping.replenishment-delay:5s}")
    public void returnDueItems() {
        replenishment.returnDueItems(null);
    }

    @Transactional
    @Scheduled(fixedDelayString = "${app.shopping.outbox-delay:750ms}")
    public void dispatch() {
        var events = jdbc.sql("""
                SELECT id, house_id, item_id, version FROM shopping_replenishment_outbox
                WHERE published_at IS NULL ORDER BY id LIMIT 20 FOR UPDATE SKIP LOCKED
                """).query(ShoppingItemReplenished.class).list();
        for (ShoppingItemReplenished event : events) {
            publisher.publishEvent(event);
            jdbc.sql("UPDATE shopping_replenishment_outbox SET published_at = now() WHERE id = :id")
                    .param("id", event.id()).update();
        }
    }
}
