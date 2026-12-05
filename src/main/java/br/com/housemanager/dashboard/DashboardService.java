package br.com.housemanager.dashboard;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import br.com.housemanager.session.UserIdentityRepository;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class DashboardService {
    private static final String MEMBER = """
            EXISTS (SELECT 1 FROM house_membership WHERE house_id = :house AND user_id = :actor)
            """;
    private static final List<String> FINANCE = List.of("financialPending", "financialOverdue");
    private static final List<String> DEFAULT_ORDER = List.of("shoppingPending", "tasksOpen", "financialPending",
            "financialOverdue", "today");
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;

    DashboardService(JdbcClient jdbc, UserIdentityRepository identities) {
        this.jdbc = jdbc;
        this.identities = identities;
    }

    Map<String, Object> read(OidcUser principal, UUID house) {
        UUID actor = identities.resolve(principal);
        var access = membership(house, actor);
        var result = new LinkedHashMap<String, Object>();
        var unavailable = new ArrayList<String>();
        indicator(result, unavailable, "shoppingPending", () -> count("""
                SELECT count(*) FROM shopping_item WHERE house_id = :house
                AND (status = 'TO_BUY' OR (status = 'PURCHASED' AND replenishes_at <= statement_timestamp()))
                AND
                """ + MEMBER, house, actor));
        indicator(result, unavailable, "tasksOpen", () -> count("""
                SELECT count(*) FROM house_task WHERE house_id = :house AND status = 'OPEN' AND
                """ + MEMBER, house, actor));
        if (access.canReadFinance()) {
            try {
                var totals = jdbc.sql("""
                        SELECT count(*) AS pending, count(*) FILTER (WHERE due_on < :today) AS overdue
                        FROM finance_expense WHERE house_id = :house AND paid_on IS NULL
                        AND EXISTS (SELECT 1 FROM house h JOIN house_membership m ON m.house_id = h.id
                            WHERE h.id = :house AND h.finance_enabled AND m.user_id = :actor
                            AND m.role IN ('CREATOR_RESIDENT', 'RESIDENT'))
                        """).param("house", house).param("actor", actor)
                        .param("today", LocalDate.now(ZoneId.of(access.timeZone())))
                        .query(FinancialCounts.class).single();
                result.put("financialPending", totals.pending());
                result.put("financialOverdue", totals.overdue());
            } catch (DataAccessException failure) {
                unavailable.addAll(FINANCE);
            }
        }
        if (!membership(house, actor).canReadFinance()) {
            FINANCE.forEach(result::remove);
            unavailable.removeAll(FINANCE);
        }
        if (!unavailable.isEmpty()) result.put("unavailableIndicators", unavailable);
        return result;
    }

    List<String> saveOrder(OidcUser user, UUID house, tools.jackson.databind.JsonNode body) {
        UUID actor = identities.resolve(user);
        membership(house, actor);
        var values = body.path("cardOrder");
        if (body.size() != 1 || !values.isArray() || values.isEmpty() || values.size() > DEFAULT_ORDER.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe a ordem de todos os cartões.");
        }
        var order = new ArrayList<String>();
        for (var value : values) order.add(value.asText());
        if (!DEFAULT_ORDER.containsAll(order) || order.stream().distinct().count() != order.size()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Informe cartões válidos.");
        int saved = jdbc.sql("""
                INSERT INTO dashboard_preference (house_id, user_id, card_order)
                SELECT house_id, user_id, :order FROM house_membership WHERE house_id = :house AND user_id = :actor
                ON CONFLICT (house_id, user_id) DO UPDATE SET card_order = EXCLUDED.card_order
                """).param("house", house).param("actor", actor).param("order", String.join(",", order)).update();
        if (saved == 0) membership(house, actor);
        return order;
    }

    List<String> order(OidcUser user, UUID house) {
        UUID actor = identities.resolve(user);
        membership(house, actor);
        return jdbc.sql("SELECT card_order FROM dashboard_preference WHERE house_id = :house AND user_id = :actor")
                .param("house", house).param("actor", actor).query(String.class).optional()
                .map(value -> List.of(value.split(","))).orElse(DEFAULT_ORDER);
    }

    List<Activity> activity(OidcUser user, UUID house, long before) {
        UUID actor = identities.resolve(user);
        membership(house, actor);
        return jdbc.sql("""
                SELECT a.id, COALESCE(NULLIF(u.display_name, ''), 'Participante') AS person, a.entity, a.action, a.occurred_at
                FROM house_activity a JOIN app_user u ON u.id = a.actor
                JOIN house_membership m ON m.house_id = a.house_id AND m.user_id = :actor
                JOIN house h ON h.id = a.house_id
                WHERE a.house_id = :house AND a.id < :before AND a.occurred_at >= now() - interval '90 days'
                AND (a.entity <> 'FINANCE' OR (h.finance_enabled AND m.role IN ('CREATOR_RESIDENT','RESIDENT')))
                ORDER BY a.id DESC LIMIT 20
                """).param("house", house).param("actor", actor).param("before", before).query(Activity.class).list();
    }

    record Activity(long id, String person, String entity, String action, java.time.OffsetDateTime occurredAt) {}

    private long count(String sql, UUID house, UUID actor) {
        return jdbc.sql(sql).param("house", house).param("actor", actor).query(Long.class).single();
    }

    private static void indicator(Map<String, Object> result, List<String> unavailable, String key, Supplier<Long> read) {
        try {
            result.put(key, read.get());
        } catch (DataAccessException failure) {
            unavailable.add(key);
        }
    }

    private Access membership(UUID house, UUID actor) {
        return jdbc.sql("""
                SELECT h.time_zone, h.finance_enabled AND m.role IN ('CREATOR_RESIDENT', 'RESIDENT') AS can_read_finance
                FROM house h JOIN house_membership m ON m.house_id = h.id WHERE h.id = :house AND m.user_id = :actor
                """).param("house", house).param("actor", actor).query(Access.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "A casa está indisponível."));
    }

    record Access(String timeZone, boolean canReadFinance) {}
    record FinancialCounts(long pending, long overdue) {}
}
