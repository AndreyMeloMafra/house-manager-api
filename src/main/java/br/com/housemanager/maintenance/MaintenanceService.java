package br.com.housemanager.maintenance;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.dashboard.HouseActivity;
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
            id, title, description, location, responsible_id, planned_on, status, created_at, repeat_days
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
        lockHouse(house, actor);
        if ("VISITOR".equals(role(house, actor))) throw MaintenanceProblem.forbidden();
        MaintenanceInput input = MaintenanceInput.parse(body);
        validateResponsible(house, input.responsibleId());

        UUID id = UUID.randomUUID();
        Occurrence item = write(jdbc.sql("""
                INSERT INTO maintenance_case (id, house_id, created_by, title, description, location, responsible_id, planned_on, repeat_days)
                VALUES (:id, :house, :actor, :title, :description, :location, :responsible, :planned, :repeat)
                RETURNING
                """ + COLUMNS).param("actor", actor), house, id, input);
        HouseActivity.record(jdbc, house, actor, "MAINTENANCE", "Registrou manutenção");
        recordStatus(id, actor, null, "OPEN", null);
        enqueue(house, id, "maintenance.case.created");
        return item;
    }

    @Transactional
    public Occurrence update(OidcUser principal, UUID house, UUID id, JsonNode body) {
        UUID actor = identities.resolve(principal);
        lockHouse(house, actor);
        String role = role(house, actor);
        if (!role.equals("CREATOR_RESIDENT") && !role.equals("RESIDENT")) throw MaintenanceProblem.forbidden();
        Occurrence current = jdbc.sql("SELECT " + COLUMNS + " FROM maintenance_case WHERE house_id = :house AND id = :id")
                .param("house", house).param("id", id).query(Occurrence.class).optional()
                .orElseThrow(MaintenanceProblem::unavailable);
        MaintenanceInput.validatePatch(body);
        MaintenanceInput input = MaintenanceInput.edit(body, current);
        if (body.has("responsibleId")) validateResponsible(house, input.responsibleId());
        String status = MaintenanceInput.nextState(body, current.status());
        Occurrence updated = write(jdbc.sql("""
                UPDATE maintenance_case SET title = :title, description = :description, location = :location,
                    responsible_id = :responsible, planned_on = :planned, repeat_days = :repeat, status = :status
                WHERE house_id = :house AND id = :id RETURNING
                """ + COLUMNS).param("status", status), house, id, input);
        HouseActivity.record(jdbc, house, actor, "MAINTENANCE", "Atualizou manutenção");
        if (!current.status().equals(status)) {
            recordStatus(id, actor, current.status(), status, MaintenanceInput.reason(body));
            if (status.equals("COMPLETED") && updated.repeatDays() != null) nextOccurrence(house, actor, updated);
        }
        enqueue(house, id, "maintenance.case.updated");
        return updated;
    }

    void verifyCase(OidcUser principal, UUID house, UUID id, boolean editing) {
        UUID actor = identities.resolve(principal);
        if (editing) lockHouse(house, actor);
        String role = role(house, actor);
        if (editing && !role.equals("CREATOR_RESIDENT") && !role.equals("RESIDENT")) throw MaintenanceProblem.forbidden();
        jdbc.sql("SELECT id FROM maintenance_case WHERE house_id = :house AND id = :id")
                .param("house", house).param("id", id).query(UUID.class).optional().orElseThrow(MaintenanceProblem::unavailable);
    }

    void announce(UUID house, UUID id) {
        enqueue(house, id, "maintenance.case.updated");
    }

    private void recordStatus(UUID id, UUID actor, String previous, String status, String reason) {
        jdbc.sql("""
                INSERT INTO maintenance_status_change (case_id, actor, previous_status, status, reason)
                VALUES (:id, :actor, :previous, :status, :reason)
                """).param("id", id).param("actor", actor).param("previous", previous)
                .param("status", status).param("reason", reason).update();
    }

    private void nextOccurrence(UUID house, UUID actor, Occurrence current) {
        var date = current.plannedOn().plusDays(current.repeatDays());
        if (date.getYear() > 9999) throw MaintenanceProblem.invalid("A próxima data excede o limite aceito.");
        jdbc.sql("""
                INSERT INTO maintenance_case (id, house_id, created_by, title, description, location, responsible_id,
                    planned_on, repeat_days, predecessor_id)
                VALUES (:id, :house, :actor, :title, :description, :location, :responsible, :planned, :repeat, :predecessor)
                ON CONFLICT (predecessor_id) DO NOTHING RETURNING id
                """).param("id", UUID.randomUUID()).param("house", house).param("actor", actor)
                .param("title", current.title()).param("description", current.description()).param("location", current.location())
                .param("responsible", current.responsibleId()).param("planned", date).param("repeat", current.repeatDays())
                .param("predecessor", current.id()).query(UUID.class).optional().ifPresent(next -> {
                    recordStatus(next, actor, null, "OPEN", null);
                    enqueue(house, next, "maintenance.case.created");
                });
    }

    private void lockHouse(UUID house, UUID actor) {
        jdbc.sql("""
                SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :actor FOR UPDATE OF h
                """).param("house", house).param("actor", actor).query(UUID.class).optional()
                .orElseThrow(MaintenanceProblem::unavailable);
    }

    private void validateResponsible(UUID house, UUID responsible) {
        if (responsible != null) {
            boolean active = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM house_membership
                        WHERE house_id = :house AND user_id = :responsible AND role <> 'VISITOR')
                    """).param("house", house).param("responsible", responsible).query(Boolean.class).single();
            if (!active) throw MaintenanceProblem.invalid("Selecione um morador com vínculo ativo nesta casa.");
        }

    }

    private Occurrence write(JdbcClient.StatementSpec statement, UUID house, UUID id, MaintenanceInput input) {
        if (input.repeatDays() != null && input.plannedOn() == null) {
            throw MaintenanceProblem.invalid("Informe a próxima data da manutenção recorrente.");
        }
        return statement.param("repeat", input.repeatDays()).param("id", id).param("house", house)
                .param("title", input.title()).param("description", input.description()).param("location", input.location())
                .param("responsible", input.responsibleId()).param("planned", input.plannedOn()).query(Occurrence.class).single();
    }

    private void enqueue(UUID house, UUID id, String type) {
        jdbc.sql("INSERT INTO maintenance_outbox (id, house_id, case_id, event_type) VALUES (:id, :house, :case, :type)")
                .param("id", UUID.randomUUID()).param("house", house).param("case", id).param("type", type).update();
    }

    private String role(UUID house, UUID actor) {
        return jdbc.sql("SELECT role FROM house_membership WHERE house_id = :house AND user_id = :actor")
                .param("house", house).param("actor", actor).query(String.class).optional()
                .orElseThrow(MaintenanceProblem::unavailable);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Occurrence(UUID id, String title, String description, String location, UUID responsibleId,
            LocalDate plannedOn, String status, OffsetDateTime createdAt, Integer repeatDays) {}
}
