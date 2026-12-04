package br.com.housemanager.maintenance;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.maintenance.outbox-enabled", matchIfMissing = true)
class MaintenanceDispatcher {
    private final JdbcClient jdbc;
    private final ApplicationEventPublisher publisher;

    MaintenanceDispatcher(JdbcClient jdbc, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.publisher = publisher;
    }

    @Scheduled(fixedDelayString = "${app.maintenance.outbox-delay:750ms}")
    @Transactional
    public void dispatch() {
        var events = jdbc.sql("""
                SELECT id, house_id, case_id, event_type FROM maintenance_outbox
                WHERE published_at IS NULL ORDER BY created_at, id LIMIT 20 FOR UPDATE SKIP LOCKED
                """).query(MaintenanceRegistered.class).list();
        for (var event : events) {
            publisher.publishEvent(event);
            jdbc.sql("UPDATE maintenance_outbox SET published_at = now() WHERE id = :id").param("id", event.id()).update();
        }
    }
}
