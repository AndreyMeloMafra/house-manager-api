package br.com.housemanager.meal;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class MealPlanService {
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher publisher;

    MealPlanService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.publisher = publisher;
    }

    Week list(OidcUser principal, UUID house, String weekStart) {
        UUID actor = identities.resolve(principal);
        var member = membership(house, actor);
        LocalDate start = date(weekStart);
        if (start.getDayOfWeek() != DayOfWeek.MONDAY) throw invalid("Selecione a segunda-feira da semana.");
        var items = jdbc.sql("""
                SELECT p.date, p.meal_type, p.description FROM meal_plan p
                WHERE p.house_id = :house AND p.date >= :start AND p.date < :end
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = p.house_id AND m.user_id = :actor)
                ORDER BY p.date, p.meal_type
                """).param("house", house).param("actor", actor).param("start", start)
                .param("end", start.plusWeeks(1)).query(Meal.class).list();
        return new Week(member.timeZone(), items);
    }

    @Transactional
    public Meal save(OidcUser principal, UUID house, String day, MealType type, JsonNode body) {
        UUID actor = identities.resolve(principal);
        membership(house, actor);
        jdbc.sql("SELECT id FROM house WHERE id = :house FOR UPDATE")
                .param("house", house).query(UUID.class).optional().orElseThrow(MealPlanService::unavailable);
        String role = membership(house, actor).role();
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) {
            throw new Problem(HttpStatus.FORBIDDEN, "MEAL_PLAN_WRITE_FORBIDDEN", "Somente moradores adultos podem editar o cardápio.");
        }
        LocalDate date = date(day);
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("description")) {
            throw invalid("Informe o plano da refeição ou deixe a posição em aberto.");
        }
        JsonNode value = body.path("description");
        if (!value.isNull() && (!value.isTextual() || value.asText().indexOf(0) >= 0)) {
            throw invalid("Informe um texto válido para a refeição.");
        }
        String text = value.isNull() ? "" : value.asText().strip();
        String description = text.isEmpty() ? null : text;
        int changed = jdbc.sql("""
                INSERT INTO meal_plan (house_id, date, meal_type, description) VALUES (:house, :date, :type, :description)
                ON CONFLICT (house_id, date, meal_type) DO UPDATE SET description = EXCLUDED.description
                WHERE meal_plan.description IS DISTINCT FROM EXCLUDED.description
                """).param("house", house).param("date", date).param("type", type.name())
                .param("description", description).update();
        if (changed != 0) publisher.publishEvent(new MealPlanChanged(house));
        return new Meal(date, type.name(), description);
    }

    private Membership membership(UUID house, UUID actor) {
        return jdbc.sql("""
                SELECT m.role, h.time_zone FROM house_membership m JOIN house h ON h.id = m.house_id
                WHERE m.house_id = :house AND m.user_id = :actor
                """).param("house", house).param("actor", actor).query(Membership.class).optional()
                .orElseThrow(MealPlanService::unavailable);
    }

    private static LocalDate date(String value) {
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {
            // O contrato retorna o mesmo problema para qualquer data inválida.
        }
        throw invalid("Informe uma data válida.");
    }

    private static Problem invalid(String detail) {
        return new Problem(HttpStatus.BAD_REQUEST, "INVALID_MEAL_PLAN", detail);
    }

    private static Problem unavailable() {
        return new Problem(HttpStatus.NOT_FOUND, "MEAL_PLAN_UNAVAILABLE", "A casa está indisponível.");
    }

    enum MealType { BREAKFAST, LUNCH, SNACK, DINNER, OTHER }
    record Meal(LocalDate date, String mealType, String description) {}
    record Week(String timeZone, List<Meal> items) {}
    record Membership(String role, String timeZone) {}

    static final class Problem extends RuntimeException {
        final HttpStatus status;
        final String code;

        Problem(HttpStatus status, String code, String detail) {
            super(detail);
            this.status = status;
            this.code = code;
        }
    }
}
