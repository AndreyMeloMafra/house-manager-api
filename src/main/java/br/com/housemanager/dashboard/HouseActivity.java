package br.com.housemanager.dashboard;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HouseActivity {
    private final JdbcClient jdbc;

    public HouseActivity(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static void record(JdbcClient jdbc, UUID house, UUID actor, String entity, String action) {
        jdbc.sql("INSERT INTO house_activity(house_id, actor, entity, action) VALUES (:house, :actor, :entity, :action)")
                .param("house", house).param("actor", actor).param("entity", entity).param("action", action).update();
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "UTC")
    void prune() {
        jdbc.sql("DELETE FROM house_activity WHERE occurred_at < now() - interval '90 days'").update();
    }
}
