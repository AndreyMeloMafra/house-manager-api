package br.com.housemanager.session;

import java.util.Locale;
import java.util.UUID;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class UserIdentityRepository {
    private final JdbcClient jdbc;

    UserIdentityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID resolve(OidcUser user) {
        UUID id = findOrCreate(user.getIssuer().toString(), user.getSubject());
        jdbc.sql("""
                UPDATE app_user SET display_name = :name, verified_email = :email
                WHERE id = :id AND (display_name, verified_email) IS DISTINCT FROM (:name, :email)
                """).param("name", displayName(user)).param("email", verifiedEmail(user)).param("id", id).update();
        return id;
    }

    public static String displayName(OidcUser user) {
        String name = user.getFullName();
        return name == null || name.isBlank() ? "Usuário" : name;
    }

    public static String verifiedEmail(OidcUser user) {
        String email = user.getEmail();
        return Boolean.TRUE.equals(user.getEmailVerified()) && email != null
                ? email.strip().toLowerCase(Locale.ROOT) : null;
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
