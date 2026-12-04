package br.com.housemanager.maintenance;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class MaintenanceService {
    private static final String COLUMNS = """
            id, title, description, location, responsible_id, planned_on, status, created_at
            """;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;

    MaintenanceService(JdbcClient jdbc, UserIdentityRepository identities) {
        this.jdbc = jdbc;
        this.identities = identities;
    }

    List<Occurrence> list(OidcUser principal, UUID house) {
        UUID actor = identities.resolve(principal);
        role(house, actor);
        return jdbc.sql("SELECT " + COLUMNS + """
                FROM maintenance_case c WHERE c.house_id = :house
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = c.house_id AND m.user_id = :actor)
                ORDER BY created_at DESC, id
                """).param("house", house).param("actor", actor).query(Occurrence.class).list();
    }

    @Transactional
    public Occurrence create(OidcUser principal, UUID house, JsonNode body) {
        UUID actor = identities.resolve(principal);
        jdbc.sql("""
                SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :actor FOR UPDATE OF h
                """).param("house", house).param("actor", actor).query(UUID.class).optional()
                .orElseThrow(MaintenanceProblem::unavailable);
        if ("VISITOR".equals(role(house, actor))) throw MaintenanceProblem.forbidden();
        MaintenanceInput input = MaintenanceInput.parse(body);
        if (input.responsibleId() != null) {
            boolean active = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM house_membership
                        WHERE house_id = :house AND user_id = :responsible AND role <> 'VISITOR')
                    """).param("house", house).param("responsible", input.responsibleId()).query(Boolean.class).single();
            if (!active) throw MaintenanceProblem.invalid("Selecione um morador com vínculo ativo nesta casa.");
        }

        UUID id = UUID.randomUUID();
        Occurrence item = jdbc.sql("""
                INSERT INTO maintenance_case (id, house_id, created_by, title, description, location, responsible_id, planned_on)
                VALUES (:id, :house, :actor, :title, :description, :location, :responsible, :planned)
                RETURNING
                """ + COLUMNS).param("id", id).param("house", house).param("actor", actor)
                .param("title", input.title()).param("description", input.description()).param("location", input.location())
                .param("responsible", input.responsibleId()).param("planned", input.plannedOn()).query(Occurrence.class).single();
        jdbc.sql("INSERT INTO maintenance_outbox (id, house_id, case_id) VALUES (:id, :house, :case)")
                .param("id", UUID.randomUUID()).param("house", house).param("case", id).update();
        return item;
    }

    private String role(UUID house, UUID actor) {
        return jdbc.sql("SELECT role FROM house_membership WHERE house_id = :house AND user_id = :actor")
                .param("house", house).param("actor", actor).query(String.class).optional()
                .orElseThrow(MaintenanceProblem::unavailable);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Occurrence(UUID id, String title, String description, String location, UUID responsibleId,
            LocalDate plannedOn, String status, OffsetDateTime createdAt) {}
}
