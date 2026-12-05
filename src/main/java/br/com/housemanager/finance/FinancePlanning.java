package br.com.housemanager.finance;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import br.com.housemanager.dashboard.HouseActivity;
import br.com.housemanager.session.UserIdentityRepository;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
class FinancePlanning {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final FinanceService finance;
    private final FinanceSummaryService summary;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;

    private final ApplicationEventPublisher events;

    FinancePlanning(FinanceService finance, FinanceSummaryService summary, JdbcClient jdbc, UserIdentityRepository identities,
            ApplicationEventPublisher events) {
        this.events = events;
        this.finance = finance;
        this.summary = summary;
        this.jdbc = jdbc;
        this.identities = identities;
    }

    @Transactional
    public List<FinanceService.Expense> installments(OidcUser user, UUID house, JsonNode body) {
        UUID actor = identities.resolve(user);
        LocalDate today = LocalDate.now(finance.authorize(house, actor, true));
        ObjectNode draft = expenseDraft(body);
        var expense = ExpenseInput.parse(draft, null);
        String tags = tags(body);
        var count = body.path("count");
        if (!count.isIntegralNumber() || !count.canConvertToInt() || count.asLong() < 1 || count.asLong() > 60) throw FinanceProblem.invalid("Informe de 1 a 60 parcelas.");
        int total = count.asInt();
        if (total > 1 && (expense.dueOn() == null || expense.amountMinor() < total)) {
            throw FinanceProblem.invalid("Informe o vencimento inicial e pelo menos um centavo por parcela.");
        }
        UUID group = total > 1 ? UUID.randomUUID() : null;
        long share = expense.amountMinor() / total;
        var results = new ArrayList<FinanceService.Expense>();
        for (int index = 1; index <= total; index++) {
            var part = draft.deepCopy().put("amountMinor", index == total ? share + expense.amountMinor() % total : share);
            if (expense.dueOn() != null) part.put("dueOn", expense.dueOn().plusMonths(index - 1).toString());
            var saved = finance.create(user, house, part);
            jdbc.sql("""
                    UPDATE finance_expense SET tags=:tags, installment_group=:group, installment_index=:index,
                    installment_count=:count WHERE house_id=:house AND id=:id
                    """).param("tags", tags).param("group", group).param("index", group == null ? null : index)
                    .param("count", group == null ? null : total).param("house", house).param("id", saved.id()).update();
            results.add(finance.find(house, saved.id(), today));
        }
        return results;
    }

    @Transactional
    public int cancelPending(OidcUser user, UUID house, UUID group) {
        UUID actor = identities.resolve(user);
        finance.authorize(house, actor, true);
        int removed = jdbc.sql("DELETE FROM finance_expense WHERE house_id=:house AND installment_group=:group AND paid_on IS NULL")
                .param("house", house).param("group", group).update();
        if (removed > 0) {
            HouseActivity.record(jdbc, house, actor, "FINANCE", "Cancelou parcelas pendentes");
            events.publishEvent(new ExpenseChanged(house));
        }
        return removed;
    }

    List<Series> series(OidcUser user, UUID house) {
        finance.authorize(house, identities.resolve(user), false);
        return jdbc.sql("""
                SELECT id, frequency, starts_on, ends_on, draft->>'description' AS description
                FROM finance_series WHERE house_id=:house ORDER BY starts_on, id
                """).param("house", house).query(Series.class).list();
    }

    @Transactional
    public UUID createSeries(OidcUser user, UUID house, JsonNode body) {
        UUID actor = identities.resolve(user);
        finance.authorize(house, actor, true);
        ObjectNode draft = expenseDraft(body);
        String frequency = body.path("frequency").asText();
        if (!frequency.equals("WEEKLY") && !frequency.equals("MONTHLY")) throw FinanceProblem.invalid("Selecione a periodicidade.");
        LocalDate starts = ExpenseInput.date(body.path("startsOn"), "Informe o início da série.");
        LocalDate ends = body.path("endsOn").isMissingNode() || body.path("endsOn").isNull() ? null
                : ExpenseInput.date(body.path("endsOn"), "Informe um fim válido.");
        if (ends != null && ends.isBefore(starts)) throw FinanceProblem.invalid("O fim não pode ser anterior ao início.");
        ExpenseInput.parse(draft, null);
        ObjectNode template = draft.deepCopy().put("tags", tags(body));
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO finance_series(id,house_id,frequency,starts_on,ends_on,draft)
                VALUES(:id,:house,:frequency,:start,:end,CAST(:draft AS jsonb))
                """).param("id", id).param("house", house).param("frequency", frequency).param("start", starts)
                .param("end", ends).param("draft", template.toString()).update();
        insertOccurrence(user, house, id, starts, template);
        return id;
    }

    @Transactional
    public int generate(OidcUser user, UUID house, UUID id, LocalDate until) {
        ZoneId zone = finance.authorize(house, identities.resolve(user), true);
        if (until.isAfter(LocalDate.now(zone).plusYears(1))) throw FinanceProblem.invalid("Gere datas até um ano à frente.");
        var series = jdbc.sql("""
                SELECT frequency, starts_on, ends_on, draft::text AS draft FROM finance_series
                WHERE house_id=:house AND id=:id FOR UPDATE
                """).param("house", house).param("id", id).query(StoredSeries.class).optional().orElseThrow(FinanceProblem::unavailable);
        ObjectNode draft = (ObjectNode) JSON.readTree(series.draft());
        int created = 0;
        for (int index = 0; index < 1000; index++) {
            LocalDate date = series.frequency().equals("WEEKLY") ? series.startsOn().plusWeeks(index) : series.startsOn().plusMonths(index);
            if (date.isAfter(until) || (series.endsOn() != null && date.isAfter(series.endsOn()))) break;
            if (insertOccurrence(user, house, id, date, draft)) created++;
        }
        return created;
    }

    private boolean insertOccurrence(OidcUser user, UUID house, UUID series, LocalDate date, ObjectNode draft) {
        boolean exists = jdbc.sql("SELECT EXISTS(SELECT 1 FROM finance_expense WHERE series_id=:series AND series_date=:date)")
                .param("series", series).param("date", date).query(Boolean.class).single();
        if (exists) return false;
        ObjectNode occurrence = draft.deepCopy().put("dueOn", date.toString());
        String tags = tags(occurrence);
        occurrence.remove("tags");
        var saved = finance.create(user, house, occurrence);
        jdbc.sql("UPDATE finance_expense SET series_id=:series,series_date=:date,tags=:tags WHERE house_id=:house AND id=:id")
                .param("series", series).param("date", date).param("tags", tags).param("house", house).param("id", saved.id()).update();
        return true;
    }

    @Transactional
    void setBudget(OidcUser user, UUID house, String month, JsonNode body) {
        finance.authorize(house, identities.resolve(user), true);
        LocalDate at = month(month).atDay(1);
        var amount = body.path("limitMinor");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() < 0) throw FinanceProblem.invalid("Informe um limite válido.");
        String category = body.path("category").asText().strip();
        if (category.length() > 120 || category.indexOf(0) >= 0) throw FinanceProblem.invalid("Informe uma categoria válida.");
        jdbc.sql("""
                INSERT INTO finance_budget(house_id, month_start, category, limit_minor) VALUES (:house,:month,:category,:amount)
                ON CONFLICT(house_id, month_start, category) DO UPDATE SET limit_minor=EXCLUDED.limit_minor
                """).param("house", house).param("month", at).param("category", category).param("amount", amount.asLong()).update();
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    List<MonthReport> evolution(OidcUser user, UUID house, String from, String to, String category, String kind) {
        finance.authorize(house, identities.resolve(user), false);
        YearMonth first = month(from);
        YearMonth last = month(to);
        long months = java.time.temporal.ChronoUnit.MONTHS.between(first, last);
        if (months < 0 || months > 23) throw FinanceProblem.invalid("Selecione um período de até 24 meses.");
        var report = new ArrayList<MonthReport>();
        for (long index = 0; index <= months; index++) {
            YearMonth period = first.plusMonths(index);
            var entries = finance.list(user, house, period.toString()).items();
            var filtered = entries.stream().filter(item -> (category == null || category.isBlank() || item.category().equalsIgnoreCase(category))
                    && (kind == null || kind.isBlank() || item.kind().equals(kind))).toList();
            var totals = jdbc.sql("""
                    SELECT category, limit_minor FROM finance_budget WHERE house_id=:house AND month_start=:month
                    ORDER BY category
                    """).param("house", house).param("month", period.atDay(1)).query(BudgetLimit.class).list();
            var budgets = totals.stream().filter(limit -> category == null || category.isBlank() || limit.category().isEmpty() || limit.category().equalsIgnoreCase(category))
                    .map(limit -> {
                        var matches = entries.stream().filter(item -> limit.category().isEmpty() || item.category().equalsIgnoreCase(limit.category())).toList();
                        var paid = sum(matches.stream().filter(item -> item.paidOn() != null).toList());
                        var committed = sum(matches.stream().filter(item -> item.paidOn() == null).toList());
                        return new Budget(limit.category(), limit.limitMinor(), paid, committed,
                                java.math.BigInteger.valueOf(limit.limitMinor()).subtract(paid).subtract(committed));
                    }).toList();
            var paid = sum(filtered.stream().filter(item -> item.paidOn() != null).toList());
            var allocation = summary.summarizeMonth(house, period.toString(), filtered);
            report.add(new MonthReport(period.toString(), sum(filtered), paid, allocation.allocationStatus(),
                    allocation.allocationPendingReason(), allocation.allocations(), budgets));
        }
        return report;
    }

    private static java.math.BigInteger sum(List<FinanceService.Expense> expenses) {
        return expenses.stream().map(item -> java.math.BigInteger.valueOf(item.amountMinor()))
                .reduce(java.math.BigInteger.ZERO, java.math.BigInteger::add);
    }

    private static YearMonth month(String value) {
        YearMonth parsed = FinanceService.parseMonth(value);
        if (parsed == null || parsed.getYear() < 1) throw FinanceProblem.invalid("Informe um mês válido.");
        return parsed;
    }

    private static ObjectNode expenseDraft(JsonNode body) {
        if (!(body.path("expense") instanceof ObjectNode draft)) throw FinanceProblem.invalid("Informe os dados da despesa.");
        return draft;
    }

    static String tags(JsonNode body) {
        var value = body.path("tags");
        if (value.isMissingNode()) return "";
        if (!value.isString()) throw FinanceProblem.invalid("Informe etiquetas válidas.");
        String tags = value.asText().strip();
        if (tags.length() > 240 || tags.indexOf(0) >= 0) throw FinanceProblem.invalid("Informe etiquetas válidas.");
        return tags;
    }

    record BudgetLimit(String category, long limitMinor) {}
    record Budget(String category, long limitMinor, java.math.BigInteger realizedMinor, java.math.BigInteger committedMinor,
            java.math.BigInteger remainingMinor) {}
    record MonthReport(String month, java.math.BigInteger expensesMinor, java.math.BigInteger paidMinor,
            String allocationStatus, String allocationPendingReason, List<FinanceSummaryService.Allocation> allocations, List<Budget> budgets) {}
    record StoredSeries(String frequency, LocalDate startsOn, LocalDate endsOn, String draft) {}
    record Series(UUID id, String frequency, LocalDate startsOn, LocalDate endsOn, String description) {}
}
