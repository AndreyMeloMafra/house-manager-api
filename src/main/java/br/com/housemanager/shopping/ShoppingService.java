package br.com.housemanager.shopping;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.dashboard.HouseActivity;
import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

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
        lockForWrite(houseId, user);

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
        HouseActivity.record(jdbc, houseId, user, "SHOPPING", "Adicionou item");
        events.publishEvent(new ShoppingItemCreated(houseId, item.id(), item.version()));
        return item;
    }

    @Transactional(noRollbackFor = ShoppingProblem.class)
    public Item get(OidcUser principal, UUID houseId, UUID itemId) {
        UUID user = identities.resolve(principal);
        role(houseId, user);
        replenishment.returnDueItems(houseId);
        return findItem(houseId, itemId, user, false);
    }

    @Transactional(noRollbackFor = ShoppingProblem.class)
    public Item update(OidcUser principal, UUID houseId, UUID itemId, String ifMatch, JsonNode body) {
        UUID user = identities.resolve(principal);
        lockForWrite(houseId, user);
        replenishment.returnDueItems(houseId);
        Item current = findItem(houseId, itemId, user, true);
        requireVersion(current, ifMatch);

        ShoppingInput.Patch patch = ShoppingInput.patch(body, current);
        ShoppingInput input = patch.input();
        String status = patch.status();
        OffsetDateTime now = jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single()
                .withOffsetSameInstant(ZoneOffset.UTC);
        OffsetDateTime purchasedAt = current.lastPurchasedAt();
        if (status.equals("PURCHASED") && !current.status().equals("PURCHASED")) purchasedAt = now;
        OffsetDateTime replenishesAt = null;
        if (status.equals("PURCHASED") && input.recurring() && purchasedAt != null) {
            replenishesAt = purchasedAt.withOffsetSameInstant(ZoneOffset.UTC).plusDays(input.replenishmentDays());
            if (!replenishesAt.isAfter(now)) {
                status = "TO_BUY";
                replenishesAt = null;
            }
        }

        var next = new Item(itemId, input.name(), input.quantity(), input.unit(), input.category(), input.priority(),
                input.recurring(), input.replenishmentDays(), input.estimatedAmountMinor(), input.notes(),
                status, current.version(), replenishesAt, purchasedAt);
        if (current.equals(next)) return current;

        Item changed = jdbc.sql("""
                UPDATE shopping_item SET name = :name, quantity = :quantity, unit = :unit, category = :category,
                    priority = :priority, recurring = :recurring, replenishment_days = :days,
                    estimated_amount_minor = :amount, notes = :notes, status = :status,
                    replenishes_at = :deadline, last_purchased_at = :purchased, version = version + 1
                WHERE house_id = :house AND id = :item
                RETURNING
                """ + FIELDS).param("house", houseId).param("item", itemId)
                .param("name", next.name()).param("quantity", next.quantity()).param("unit", next.unit())
                .param("category", next.category()).param("priority", next.priority()).param("recurring", next.recurring())
                .param("days", next.replenishmentDays()).param("amount", next.estimatedAmountMinor())
                .param("notes", next.notes()).param("status", next.status()).param("deadline", next.replenishesAt())
                .param("purchased", next.lastPurchasedAt()).query(Item.class).single();
        HouseActivity.record(jdbc, houseId, user, "SHOPPING", "Alterou item");
        events.publishEvent(new ShoppingItemUpdated(houseId, itemId, changed.version()));
        return changed;
    }

    @Transactional(noRollbackFor = ShoppingProblem.class)
    public void delete(OidcUser principal, UUID houseId, UUID itemId, String ifMatch) {
        UUID user = identities.resolve(principal);
        lockForWrite(houseId, user);
        replenishment.returnDueItems(houseId);
        Item current = findItem(houseId, itemId, user, true);
        requireVersion(current, ifMatch);
        jdbc.sql("""
                WITH removed AS (
                    DELETE FROM shopping_item WHERE house_id = :house AND id = :item
                    RETURNING house_id, id, version
                )
                INSERT INTO shopping_item_outbox (house_id, item_id, version, event_type)
                SELECT house_id, id, version + 1, 'shopping.item.deleted' FROM removed
                """).param("house", houseId).param("item", itemId).update();
    }

    private static void requireVersion(Item current, String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) throw ShoppingProblem.versionRequired();
        if (!etag(current).equals(ifMatch.trim())) throw ShoppingProblem.versionMismatch();
    }

    static String etag(Item item) {
        return "\"" + item.version() + "\"";
    }

    private Item findItem(UUID houseId, UUID itemId, UUID user, boolean lock) {
        return jdbc.sql("SELECT " + FIELDS + """
                FROM shopping_item s WHERE house_id = :house AND id = :item
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = s.house_id AND m.user_id = :user)
                """ + (lock ? " FOR UPDATE" : ""))
                .param("house", houseId).param("item", itemId).param("user", user)
                .query(Item.class).optional().orElseThrow(ShoppingProblem::missingItem);
    }

    private void lockForWrite(UUID houseId, UUID user) {
        jdbc.sql("""
                SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :user FOR UPDATE OF h
                """).param("house", houseId).param("user", user).query(UUID.class).optional()
                .orElseThrow(ShoppingProblem::unavailable);
        checkWrite(houseId, user);
    }

    void checkWrite(UUID houseId, UUID user) {
        String role = role(houseId, user);
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) throw ShoppingProblem.forbidden();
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
