package br.com.housemanager.session;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UserIdentityRepository {
    private final JdbcClient jdbc;

    UserIdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID findOrCreate(String issuer, String subject) {
        return jdbc.sql("""
                INSERT INTO app_user (id, issuer, subject)
                VALUES (:id, :issuer, :subject)
                ON CONFLICT (issuer, subject) DO UPDATE SET subject = EXCLUDED.subject
                RETURNING id
                """)
                .param("id", UUID.randomUUID())
                .param("issuer", issuer)
                .param("subject", subject)
                .query(UUID.class)
                .single();
    }
}
