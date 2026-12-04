package br.com.housemanager.finance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class FinanceService {
    private static final String COLUMNS = """
            id, description, kind, category, responsible_id, shared, amount_minor, due_on, paid_on
            """;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher events;

    FinanceService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
    }

    List<Expense> list(OidcUser principal, UUID house, String month) {
        UUID actor = identities.resolve(principal);
        LocalDate today = authorize(house, actor, false);
        YearMonth period = parseMonth(month);
        return jdbc.sql("SELECT " + COLUMNS + """
                FROM finance_expense e WHERE e.house_id = :house
                AND (CAST(:start AS date) IS NULL OR (due_on >= :start AND due_on < :end))
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = e.house_id AND m.user_id = :actor
                    AND m.role IN ('RESIDENT', 'CREATOR_RESIDENT'))
                ORDER BY due_on NULLS LAST, created_at DESC, id
                """).param("house", house).param("actor", actor)
                .param("start", period == null ? null : period.atDay(1))
                .param("end", period == null ? null : period.plusMonths(1).atDay(1))
                .query((row, index) -> map(row, today)).list();
    }

    @Transactional
    public Expense create(OidcUser principal, UUID house, JsonNode body) {
        UUID actor = identities.resolve(principal);
        LocalDate today = authorize(house, actor, true);
        ExpenseInput input = ExpenseInput.parse(body, null);
        checkResponsible(house, input.responsibleId());
        var query = jdbc.sql("""
                INSERT INTO finance_expense (id, house_id, created_by, description, kind, category, responsible_id,
                    shared, amount_minor, due_on)
                VALUES (:id, :house, :actor, :description, :kind, :category, :responsible, :shared, :amount, :due)
                RETURNING
                """ + COLUMNS).param("actor", actor);
        Expense result = fields(query, input, house, UUID.randomUUID()).query((row, index) -> map(row, today)).single();
        events.publishEvent(new ExpenseChanged(house));
        return result;
    }

    @Transactional
    public Expense update(OidcUser principal, UUID house, UUID id, JsonNode body) {
        UUID actor = identities.resolve(principal);
        LocalDate today = authorize(house, actor, true);
        Expense current = jdbc.sql("SELECT " + COLUMNS + "FROM finance_expense WHERE house_id = :house AND id = :id")
                .param("house", house).param("id", id).query((row, index) -> map(row, today))
                .optional().orElseThrow(FinanceProblem::unavailable);
        ExpenseInput input = ExpenseInput.parse(body, current.input());
        if (body.has("responsibleId") && !input.responsibleId().equals(current.responsibleId())) {
            checkResponsible(house, input.responsibleId());
        }
        if (input.equals(current.input())) return current;
        var query = jdbc.sql("""
                UPDATE finance_expense SET description = :description, kind = :kind, category = :category,
                    responsible_id = :responsible, shared = :shared, amount_minor = :amount, due_on = :due
                WHERE house_id = :house AND id = :id RETURNING
                """ + COLUMNS);
        Expense result = fields(query, input, house, id).query((row, index) -> map(row, today)).single();
        jdbc.sql("""
                INSERT INTO finance_expense_audit (house_id, expense_id, actor_id, action)
                VALUES (:house, :id, :actor, 'EXPENSE_EDITED')
                """).param("house", house).param("id", id).param("actor", actor).update();
        events.publishEvent(new ExpenseChanged(house));
        return result;
    }

    private LocalDate authorize(UUID house, UUID actor, boolean lock) {
        if (lock) {
            jdbc.sql("""
                    SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                    WHERE h.id = :house AND m.user_id = :actor FOR UPDATE OF h
                    """).param("house", house).param("actor", actor).query(UUID.class).optional()
                    .orElseThrow(FinanceProblem::unavailable);
        }
        Membership member = jdbc.sql("""
                SELECT m.role, h.time_zone FROM house_membership m JOIN house h ON h.id = m.house_id
                WHERE m.house_id = :house AND m.user_id = :actor
                """).param("house", house).param("actor", actor).query(Membership.class).optional()
                .orElseThrow(FinanceProblem::unavailable);
        if (!member.role().equals("RESIDENT") && !member.role().equals("CREATOR_RESIDENT")) {
            throw FinanceProblem.forbidden();
        }
        return LocalDate.now(ZoneId.of(member.timeZone()));
    }

    private void checkResponsible(UUID house, UUID responsible) {
        boolean active = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM house_membership WHERE house_id = :house AND user_id = :user
                    AND role IN ('RESIDENT', 'CREATOR_RESIDENT'))
                """).param("house", house).param("user", responsible).query(Boolean.class).single();
        if (!active) throw FinanceProblem.invalid("Selecione um morador ativo desta casa.");
    }

    private static YearMonth parseMonth(String value) {
        if (value == null) return null;
        if (value.matches("[0-9]{4}-[0-9]{2}")) {
            try {
                return YearMonth.parse(value);
            } catch (DateTimeParseException ignored) {
                // Use a mensagem de domínio para qualquer mês inválido.
            }
        }
        throw FinanceProblem.invalid("Informe o mês no formato AAAA-MM.");
    }

    private static JdbcClient.StatementSpec fields(JdbcClient.StatementSpec query, ExpenseInput input, UUID house, UUID id) {
        return query.param("house", house).param("id", id).param("description", input.description())
                .param("kind", input.kind()).param("category", input.category()).param("responsible", input.responsibleId())
                .param("shared", input.shared()).param("amount", input.amountMinor()).param("due", input.dueOn());
    }

    private static Expense map(ResultSet row, LocalDate today) throws SQLException {
        LocalDate due = row.getObject("due_on", LocalDate.class);
        LocalDate paid = row.getObject("paid_on", LocalDate.class);
        String dueStatus = paid != null ? "PAID" : due == null ? "NO_DUE_DATE" : due.isBefore(today) ? "OVERDUE" : "DUE";
        return new Expense(row.getObject("id", UUID.class), row.getString("description"), row.getString("kind"),
                row.getString("category"), row.getObject("responsible_id", UUID.class), row.getBoolean("shared"),
                row.getLong("amount_minor"), due, paid == null ? "PENDING" : "PAID", dueStatus, paid);
    }

    record Membership(String role, String timeZone) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Expense(UUID id, String description, String kind, String category, UUID responsibleId, boolean shared,
            long amountMinor, LocalDate dueOn, String paymentStatus, String dueStatus, LocalDate paidOn) {
        ExpenseInput input() {
            return new ExpenseInput(description, kind, category, responsibleId, shared, amountMinor, dueOn);
        }
    }
}
