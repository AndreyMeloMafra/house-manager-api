package br.com.housemanager.house;

import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@ConditionalOnProperty(name = "app.houses.outbox-enabled", matchIfMissing = true)
class HouseDeletionDispatcher {
    private final JdbcClient jdbc;
    private final HouseSocket socket;

    HouseDeletionDispatcher(JdbcClient jdbc, HouseSocket socket) {
        this.jdbc = jdbc;
        this.socket = socket;
    }

    @Scheduled(fixedDelayString = "${app.houses.outbox-delay:750ms}")
    @Transactional
    public void dispatch() {
        var events = jdbc.sql("""
                SELECT id, house_id, version, audience FROM house_deletion_outbox
                WHERE published_at IS NULL ORDER BY created_at, id LIMIT 20 FOR UPDATE SKIP LOCKED
                """).query((row, number) -> new Deletion(row.getObject("id", UUID.class),
                        row.getObject("house_id", UUID.class), row.getLong("version"),
                        Arrays.stream((String[]) row.getArray("audience").getArray())
                                .map(UUID::fromString).collect(Collectors.toUnmodifiableSet()))).list();

        for (Deletion event : events) {
            socket.deleted(event);
            jdbc.sql("UPDATE house_deletion_outbox SET published_at = now() WHERE id = :id")
                    .param("id", event.id()).update();
        }
    }

    record Deletion(UUID id, UUID houseId, long version, Set<UUID> audience) {}
}
