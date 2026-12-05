package br.com.housemanager.finance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import br.com.housemanager.dashboard.HouseActivity;
import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class FinanceService {
    private static final String COLUMNS = """
            id, description, kind, category, responsible_id, shared, amount_minor, due_on, paid_on, tags, installment_group, installment_index, installment_count, series_id
            """;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher events;

    FinanceService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
    }

    ExpenseList list(OidcUser principal, UUID house, String month) {
        UUID actor = identities.resolve(principal);
        ZoneId zone = authorize(house, actor, false);
        LocalDate today = LocalDate.now(zone);
        YearMonth period = parseMonth(month);
        List<Expense> items = jdbc.sql("SELECT " + COLUMNS + """
                FROM finance_expense e WHERE e.house_id = :house
                AND (CAST(:start AS date) IS NULL OR (due_on >= :start AND due_on < :end))
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = e.house_id AND m.user_id = :actor
                    AND m.role IN ('RESIDENT', 'CREATOR_RESIDENT'))
                ORDER BY due_on NULLS LAST, created_at DESC, id
                """).param("house", house).param("actor", actor)
                .param("start", period == null ? null : period.atDay(1))
                .param("end", period == null ? null : period.plusMonths(1).atDay(1))
                .query((row, index) -> map(row, today)).list();
        return new ExpenseList(zone.getId(), items);
    }

    @Transactional
    public Expense create(OidcUser principal, UUID house, JsonNode body) {
        UUID actor = identities.resolve(principal);
        LocalDate today = LocalDate.now(authorize(house, actor, true));
        ExpenseInput input = ExpenseInput.parse(body, null);
        checkResponsible(house, input.responsibleId());
        var query = jdbc.sql("""
                INSERT INTO finance_expense (id, house_id, created_by, description, kind, category, responsible_id,
                    shared, amount_minor, due_on)
                VALUES (:id, :house, :actor, :description, :kind, :category, :responsible, :shared, :amount, :due)
                RETURNING
                """ + COLUMNS).param("actor", actor);
        Expense result = fields(query, input, house, UUID.randomUUID()).query((row, index) -> map(row, today)).single();
        HouseActivity.record(jdbc, house, actor, "FINANCE", "Criou despesa");
        events.publishEvent(new ExpenseChanged(house));
        return result;
    }

    @Transactional
    public Expense update(OidcUser principal, UUID house, UUID id, JsonNode body) {
        UUID actor = identities.resolve(principal);
        LocalDate today = LocalDate.now(authorize(house, actor, true));
        Expense current = find(house, id, today);
        JsonNode fields = body;
        String tags = current.tags() == null ? "" : current.tags();
        if (body instanceof tools.jackson.databind.node.ObjectNode object && object.has("tags")) {
            var copy = object.deepCopy();
            tags = FinancePlanning.tags(body);
            copy.remove("tags");
            fields = copy;
        }
        ExpenseInput input = fields != null && fields.isObject() && fields.isEmpty() && body.has("tags") ? current.input() : ExpenseInput.parse(fields, current.input());
        if (current.installmentGroup() != null && input.dueOn() == null) {
            throw FinanceProblem.invalid("Informe o vencimento da parcela.");
        }
        if (body.has("responsibleId") && !input.responsibleId().equals(current.responsibleId())) {
            checkResponsible(house, input.responsibleId());
        }
        if (input.equals(current.input()) && Objects.equals(tags, current.tags() == null ? "" : current.tags())) return current;
        var query = jdbc.sql("""
                UPDATE finance_expense SET description = :description, kind = :kind, category = :category,
                    responsible_id = :responsible, shared = :shared, amount_minor = :amount, due_on = :due, tags = :tags
                WHERE house_id = :house AND id = :id RETURNING
                """ + COLUMNS);
        Expense result = fields(query, input, house, id).param("tags", tags).query((row, index) -> map(row, today)).single();
        audit(house, id, actor, "EXPENSE_EDITED");
        HouseActivity.record(jdbc, house, actor, "FINANCE", "Editou despesa");
        events.publishEvent(new ExpenseChanged(house));
        return result;
    }

    @Transactional
    public Expense recordPayment(OidcUser principal, UUID house, UUID id, JsonNode body) {
        UUID actor = identities.resolve(principal);
        LocalDate today = LocalDate.now(authorize(house, actor, true));
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("paidOn")) {
            throw FinanceProblem.invalid("Informe somente a data do pagamento.");
        }
        LocalDate paidOn = ExpenseInput.date(body.path("paidOn"), "Informe uma data de pagamento válida.");
        Expense current = find(house, id, today);
        if (current.paidOn() != null && !current.paidOn().equals(paidOn)) throw FinanceProblem.paymentConflict();
        return changePayment(house, actor, current, paidOn, today);
    }

    @Transactional
    public Expense undoPayment(OidcUser principal, UUID house, UUID id) {
        UUID actor = identities.resolve(principal);
        LocalDate today = LocalDate.now(authorize(house, actor, true));
        return changePayment(house, actor, find(house, id, today), null, today);
    }

    private Expense changePayment(UUID house, UUID actor, Expense current, LocalDate paidOn, LocalDate today) {
        if (Objects.equals(current.paidOn(), paidOn)) return current;
        Expense result = jdbc.sql("""
                UPDATE finance_expense SET paid_on = :date WHERE house_id = :house AND id = :id RETURNING
                """ + COLUMNS).param("date", paidOn).param("house", house).param("id", current.id())
                .query((row, index) -> map(row, today)).single();
        HouseActivity.record(jdbc, house, actor, "FINANCE", paidOn == null ? "Desfez pagamento" : "Registrou pagamento");
        if (paidOn == null) audit(house, current.id(), actor, "PAYMENT_REVERSED");
        events.publishEvent(new ExpenseChanged(house));
        return result;
    }

    @Transactional
    public void upsertOwnIncome(OidcUser principal, UUID house, String month, UUID user, JsonNode body) {
        UUID actor = identities.resolve(principal);
        if (!actor.equals(user)) throw FinanceProblem.incomeForbidden();
        try {
            authorize(house, actor, true);
        } catch (FinanceProblem failure) {
            if (failure.status == HttpStatus.NOT_FOUND) throw FinanceProblem.incomeForbidden();
            throw failure;
        }
        YearMonth period = parseMonth(month);
        if (period.getYear() < 1) throw FinanceProblem.invalidIncome();
        if (body == null || !body.isObject() || body.size() != 1) throw FinanceProblem.invalidIncome();
        JsonNode amount = body.path("amountMinor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() < 0) {
            throw FinanceProblem.invalidIncome();
        }
        int changed = jdbc.sql("""
                INSERT INTO finance_income (house_id, month_start, user_id, amount_minor)
                VALUES (:house, :month, :user, :amount)
                ON CONFLICT (house_id, month_start, user_id)
                DO UPDATE SET amount_minor = EXCLUDED.amount_minor
                WHERE finance_income.amount_minor <> EXCLUDED.amount_minor
                """).param("house", house).param("month", period.atDay(1)).param("user", actor)
                .param("amount", amount.asLong()).update();
        if (changed != 0) events.publishEvent(new IncomeChanged(house, month));
    }

    Expense find(UUID house, UUID id, LocalDate today) {
        return jdbc.sql("SELECT " + COLUMNS + "FROM finance_expense WHERE house_id = :house AND id = :id")
                .param("house", house).param("id", id).query((row, index) -> map(row, today))
                .optional().orElseThrow(FinanceProblem::unavailable);
    }

    private void audit(UUID house, UUID id, UUID actor, String action) {
        jdbc.sql("""
                INSERT INTO finance_expense_audit (house_id, expense_id, actor_id, action)
                VALUES (:house, :id, :actor, :action)
                """).param("house", house).param("id", id).param("actor", actor).param("action", action).update();
    }

    ZoneId authorize(UUID house, UUID actor, boolean lock) {
        if (lock) {
            jdbc.sql("""
                    SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                    WHERE h.id = :house AND m.user_id = :actor FOR UPDATE OF h
                    """).param("house", house).param("actor", actor).query(UUID.class).optional()
                    .orElseThrow(FinanceProblem::unavailable);
        }
        Membership member = jdbc.sql("""
                SELECT m.role, h.time_zone, h.finance_enabled FROM house_membership m JOIN house h ON h.id = m.house_id
                WHERE m.house_id = :house AND m.user_id = :actor
                """).param("house", house).param("actor", actor).query(Membership.class).optional()
                .orElseThrow(FinanceProblem::unavailable);
        if (!member.financeEnabled() || !member.role().equals("RESIDENT") && !member.role().equals("CREATOR_RESIDENT")) {
            throw FinanceProblem.forbidden();
        }
        return ZoneId.of(member.timeZone());
    }

    private void checkResponsible(UUID house, UUID responsible) {
        boolean active = jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM house_membership WHERE house_id = :house AND user_id = :user
                    AND role IN ('RESIDENT', 'CREATOR_RESIDENT'))
                """).param("house", house).param("user", responsible).query(Boolean.class).single();
        if (!active) throw FinanceProblem.invalid("Selecione um morador ativo desta casa.");
    }

    static YearMonth parseMonth(String value) {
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
                row.getLong("amount_minor"), due, paid == null ? "PENDING" : "PAID", dueStatus, paid, (row.getString("tags").isEmpty() ? null : row.getString("tags")), row.getObject("installment_group", UUID.class),
                row.getObject("installment_index", Integer.class), row.getObject("installment_count", Integer.class),
                row.getObject("series_id", UUID.class));
    }

    record ExpenseList(String timeZone, List<Expense> items) {}

    record Membership(String role, String timeZone, boolean financeEnabled) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Expense(UUID id, String description, String kind, String category, UUID responsibleId, boolean shared,
            long amountMinor, LocalDate dueOn, String paymentStatus, String dueStatus, LocalDate paidOn, String tags,
            UUID installmentGroup, Integer installmentIndex, Integer installmentCount, UUID seriesId) {
        ExpenseInput input() {
            return new ExpenseInput(description, kind, category, responsibleId, shared, amountMinor, dueOn);
        }
    }
}
