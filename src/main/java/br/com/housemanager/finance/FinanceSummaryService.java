package br.com.housemanager.finance;

import java.math.BigInteger;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class FinanceSummaryService {
    private static final BigInteger ZERO = BigInteger.ZERO;
    private final FinanceService finance;
    private final JdbcClient jdbc;

    FinanceSummaryService(FinanceService finance, JdbcClient jdbc) {
        this.finance = finance;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Summary read(OidcUser principal, UUID house, String month) {
        return summarizeMonth(house, month, finance.list(principal, house, month).items());
    }

    Summary summarizeMonth(UUID house, String month, List<FinanceService.Expense> expenses) {
        var members = jdbc.sql("""
                SELECT m.user_id, i.amount_minor AS income_minor
                FROM house_membership m
                LEFT JOIN finance_income i ON i.house_id = m.house_id AND i.user_id = m.user_id
                    AND i.month_start = :month
                WHERE m.house_id = :house AND m.role IN ('CREATOR_RESIDENT', 'RESIDENT')
                ORDER BY m.user_id
                """).param("month", YearMonth.parse(month).atDay(1)).param("house", house).query(Income.class).list();
        return summarize(month, members, expenses);
    }

    private static Summary summarize(String month, List<Income> members, List<FinanceService.Expense> expenses) {
        BigInteger income = members.stream().map(Income::incomeMinor).filter(Objects::nonNull)
                .map(BigInteger::valueOf).reduce(ZERO, BigInteger::add);
        String reason = members.stream().anyMatch(member -> member.incomeMinor() == null) ? "MISSING_INCOME"
                : income.signum() == 0 ? "ZERO_TOTAL_INCOME" : null;
        Map<UUID, BigInteger> individual = new HashMap<>();
        Map<UUID, BigInteger> shared = new HashMap<>();
        Map<UUID, BigInteger> responsible = new HashMap<>();
        BigInteger total = ZERO;
        BigInteger paid = ZERO;
        for (var expense : expenses) {
            BigInteger amount = BigInteger.valueOf(expense.amountMinor());
            total = total.add(amount);
            if (expense.paidOn() != null) paid = paid.add(amount);
            responsible.merge(expense.responsibleId(), amount, BigInteger::add);
            if (!expense.shared()) individual.merge(expense.responsibleId(), amount, BigInteger::add);
            else if (reason == null) allocate(amount, income, members, shared);
        }
        List<Allocation> allocations = members.stream().map(member -> {
            UUID id = member.userId();
            BigInteger individualOwed = individual.getOrDefault(id, ZERO);
            BigInteger sharedOwed = reason == null ? shared.getOrDefault(id, ZERO) : null;
            return new Allocation(id, member.incomeMinor(), sharedOwed == null ? null : individualOwed.add(sharedOwed),
                    responsible.getOrDefault(id, ZERO), sharedOwed, individualOwed);
        }).toList();
        return new Summary(month, income, total, paid, total.subtract(paid), income.subtract(total), allocations,
                reason == null ? "READY" : "PENDING", reason);
    }

    private static void allocate(BigInteger amount, BigInteger income, List<Income> members, Map<UUID, BigInteger> shared) {
        var remainders = new ArrayList<Remainder>(members.size());
        BigInteger remaining = amount;
        for (var member : members) {
            var division = amount.multiply(BigInteger.valueOf(member.incomeMinor())).divideAndRemainder(income);
            shared.merge(member.userId(), division[0], BigInteger::add);
            remaining = remaining.subtract(division[0]);
            remainders.add(new Remainder(member.userId(), division[1]));
        }
        remainders.sort(Comparator.comparing(Remainder::fraction).reversed().thenComparing(r -> r.userId().toString()));
        int extra = remaining.intValueExact();
        for (int index = 0; index < extra; index++) {
            shared.merge(remainders.get(index).userId(), BigInteger.ONE, BigInteger::add);
        }
    }

    record Income(UUID userId, Long incomeMinor) {}

    private record Remainder(UUID userId, BigInteger fraction) {}

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record Allocation(UUID userId, Long incomeMinor, BigInteger owedMinor, BigInteger responsibleMinor,
            BigInteger sharedOwedMinor, BigInteger individualOwedMinor) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Summary(String month, BigInteger incomeMinor, BigInteger expensesMinor, BigInteger paidMinor,
            BigInteger pendingMinor, BigInteger balanceMinor, List<Allocation> allocations,
            String allocationStatus, String allocationPendingReason) {}
}
