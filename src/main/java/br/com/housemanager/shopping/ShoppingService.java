package br.com.housemanager.shopping;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class ShoppingService {
    private static final String FIELDS = """
            id, name, quantity, unit, category, priority, recurring, replenishment_days,
            estimated_amount_minor, notes, status, version, replenishes_at, last_purchased_at
            """;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher events;

    private final ShoppingReplenishment replenishment;

    ShoppingService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events,
            ShoppingReplenishment replenishment) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
        this.replenishment = replenishment;
    }

    @Transactional
    public ShoppingList list(OidcUser principal, UUID houseId, String status, Boolean recurring) {
        UUID user = identities.resolve(principal);
        String timeZone = jdbc.sql("""
                SELECT h.time_zone FROM house h JOIN house_membership m ON h.id = m.house_id
                WHERE h.id = :house AND m.user_id = :user
                """).param("house", houseId).param("user", user).query(String.class).optional()
                .orElseThrow(ShoppingProblem::unavailable);
        if (status != null && !status.equals("TO_BUY") && !status.equals("PURCHASED")) {
            throw ShoppingProblem.invalid("Informe um status válido.");
        }
        replenishment.returnDueItems(houseId);
        var items = jdbc.sql("SELECT " + FIELDS + """
                FROM shopping_item s WHERE house_id = :house
                AND (CAST(:status AS text) IS NULL OR status = :status)
                AND (CAST(:recurring AS boolean) IS NULL OR recurring = :recurring)
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = s.house_id AND m.user_id = :user)
                ORDER BY created_at DESC, id
                """).param("house", houseId).param("status", status).param("recurring", recurring)
                .param("user", user).query(Item.class).list();
        return new ShoppingList(timeZone, items);
    }

    @Transactional
    public Item create(OidcUser principal, UUID houseId, ShoppingInput input) {
        UUID user = identities.resolve(principal);
        jdbc.sql("""
                SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :user FOR UPDATE OF h
                """).param("house", houseId).param("user", user).query(UUID.class).optional()
                .orElseThrow(ShoppingProblem::unavailable);
        String role = role(houseId, user);
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) throw ShoppingProblem.forbidden();

        Item item = jdbc.sql("""
                INSERT INTO shopping_item (id, house_id, created_by_user_id, name, quantity, unit, category,
                    priority, recurring, replenishment_days, estimated_amount_minor, notes)
                VALUES (:id, :house, :user, :name, :quantity, :unit, :category,
                    :priority, :recurring, :days, :amount, :notes)
                RETURNING
                """ + FIELDS).param("id", UUID.randomUUID()).param("house", houseId).param("user", user)
                .param("name", input.name()).param("quantity", input.quantity()).param("unit", input.unit())
                .param("category", input.category()).param("priority", input.priority()).param("recurring", input.recurring())
                .param("days", input.replenishmentDays()).param("amount", input.estimatedAmountMinor())
                .param("notes", input.notes()).query(Item.class).single();
        events.publishEvent(new ShoppingItemCreated(houseId, item.id(), item.version()));
        return item;
    }

    private String role(UUID house, UUID user) {
        return jdbc.sql("SELECT role FROM house_membership WHERE house_id = :house AND user_id = :user")
                .param("house", house).param("user", user).query(String.class).optional()
                .orElseThrow(ShoppingProblem::unavailable);
    }

    record ShoppingList(String timeZone, List<Item> items) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Item(UUID id, String name, BigDecimal quantity, String unit, String category, String priority,
            boolean recurring, Integer replenishmentDays, Long estimatedAmountMinor, String notes,
            String status, long version, OffsetDateTime replenishesAt, OffsetDateTime lastPurchasedAt) {}
}
