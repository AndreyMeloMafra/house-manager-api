package br.com.housemanager.house;

import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.context.ApplicationEventPublisher;
import tools.jackson.databind.JsonNode;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class HouseService {
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;

    private final ApplicationEventPublisher events;

    HouseService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
    }

    @Transactional
    public House create(OidcUser principal, HouseInput input) {
        // The identity upsert holds the user row lock through commit, serializing address checks per user.
        UUID userId = identity(principal);
        String streetKey = HouseInput.addressKey(input.street());
        String numberKey = HouseInput.addressKey(input.number());
        String complementKey = HouseInput.addressKey(input.complement());
        checkAddress(userId, null, input, streetKey, numberKey, complementKey);

        UUID houseId = UUID.randomUUID();
        House house = jdbc.sql("""
                INSERT INTO house (id, name, street, number, complement,
                    street_key, number_key, complement_key, created_by_user_id)
                VALUES (:id, :name, :street, :number, :complement,
                    :streetKey, :numberKey, :complementKey, :userId)
                RETURNING id, name, street, number, complement, version
                """).param("id", houseId).param("name", input.name())
                .param("street", input.street()).param("number", input.number()).param("complement", input.complement())
                .param("streetKey", input.street() == null ? null : streetKey)
                .param("numberKey", input.number() == null ? null : numberKey)
                .param("complementKey", complementKey).param("userId", userId)
                .query(House.class).single();
        jdbc.sql("""
                INSERT INTO house_membership (house_id, user_id, role, created_by_user_id)
                VALUES (:houseId, :userId, 'CREATOR_RESIDENT', :userId)
                """).param("houseId", houseId).param("userId", userId).update();
        return house;
    }

    public List<House> list(OidcUser principal) {
        return jdbc.sql("""
                SELECT h.id, h.name, h.street, h.number, h.complement, h.version
                FROM house h JOIN house_membership m ON h.id = m.house_id
                WHERE m.user_id = :userId
                ORDER BY h.created_at, h.id
                """).param("userId", identity(principal)).query(House.class).list();
    }

    public House get(OidcUser principal, UUID houseId) {
        return jdbc.sql("""
                SELECT h.id, h.name, h.street, h.number, h.complement, h.version
                FROM house h JOIN house_membership m ON h.id = m.house_id
                WHERE h.id = :houseId AND m.user_id = :userId
                """).param("houseId", houseId).param("userId", identity(principal))
                .query(House.class).optional().orElseThrow(HouseProblem::unavailable);
    }

    String role(OidcUser principal, UUID houseId) {
        return membership(identity(principal), houseId, false).orElseThrow(HouseProblem::unavailable);
    }

    @Transactional
    public void delete(OidcUser principal, UUID houseId) {
        UUID userId = identity(principal);
        lockAccessibleHouse(userId, houseId);
        String role = membership(userId, houseId, true).orElseThrow(HouseProblem::unavailable);
        if (!"CREATOR_RESIDENT".equals(role)) throw HouseProblem.deletionForbidden();

        String audience = jdbc.sql("""
                SELECT ARRAY(SELECT user_id::text FROM house_membership WHERE house_id = :id)::text
                """).param("id", houseId).query(String.class).single();
        long version = jdbc.sql("""
                DELETE FROM house WHERE id = :id AND created_by_user_id = :userId RETURNING version
                """).param("id", houseId).param("userId", userId)
                .query(Long.class).optional().orElseThrow(HouseProblem::deletionForbidden);
        jdbc.sql("""
                INSERT INTO house_deletion_outbox (id, house_id, version, audience)
                VALUES (:eventId, :houseId, :version, CAST(:audience AS text[]))
                """).param("eventId", UUID.randomUUID()).param("houseId", houseId)
                .param("version", version + 1).param("audience", audience).update();
    }

    boolean canAccess(UUID userId, UUID houseId) {
        return membership(userId, houseId, false).isPresent();
    }

    boolean canAccessFinance(UUID userId, UUID houseId) {
        return membership(userId, houseId, false).map(HouseService::allowsEdit).orElse(false) && financeEnabled(houseId);
    }

    boolean financeEnabled(UUID houseId) {
        return jdbc.sql("SELECT finance_enabled FROM house WHERE id = :house").param("house", houseId)
                .query(Boolean.class).optional().orElse(false);
    }

    private House lockAccessibleHouse(UUID userId, UUID houseId) {
        return jdbc.sql("""
                SELECT h.id, h.name, h.street, h.number, h.complement, h.version
                FROM house h JOIN house_membership m ON h.id = m.house_id
                WHERE h.id = :houseId AND m.user_id = :userId FOR UPDATE OF h
                """).param("houseId", houseId).param("userId", userId)
                .query(House.class).optional().orElseThrow(HouseProblem::unavailable);
    }

    private java.util.Optional<String> membership(UUID userId, UUID houseId, boolean lock) {
        String sql = "SELECT role FROM house_membership WHERE user_id = :userId AND house_id = :houseId";
        return jdbc.sql(lock ? sql + " FOR UPDATE" : sql).param("userId", userId)
                .param("houseId", houseId).query(String.class).optional();
    }

    static boolean allowsEdit(String role) {
        return role.equals("CREATOR_RESIDENT") || role.equals("RESIDENT");
    }

    @Transactional
    public House update(OidcUser principal, UUID houseId, String ifMatch, JsonNode body) {
        UUID userId = identity(principal);
        House current = lockAccessibleHouse(userId, houseId);
        String role = membership(userId, houseId, true).orElseThrow(HouseProblem::unavailable);
        if (!allowsEdit(role)) throw HouseProblem.forbidden();
        if (ifMatch == null || ifMatch.isBlank()) throw HouseProblem.versionRequired();

        if (!etag(current).equals(ifMatch.trim())) throw HouseProblem.versionMismatch();

        HouseInput input = HouseInput.patch(body, current);
        String streetKey = HouseInput.addressKey(input.street());
        String numberKey = HouseInput.addressKey(input.number());
        String complementKey = HouseInput.addressKey(input.complement());
        checkAddress(userId, houseId, input, streetKey, numberKey, complementKey);
        House updated = jdbc.sql("""
                UPDATE house SET name = :name, street = :street, number = :number, complement = :complement,
                    street_key = :streetKey, number_key = :numberKey, complement_key = :complementKey,
                    updated_at = now(), version = version + 1 WHERE id = :id
                RETURNING id, name, street, number, complement, version
                """).param("id", houseId).param("name", input.name())
                .param("street", input.street()).param("number", input.number()).param("complement", input.complement())
                .param("streetKey", input.street() == null ? null : streetKey)
                .param("numberKey", input.number() == null ? null : numberKey)
                .param("complementKey", complementKey).query(House.class).single();
        events.publishEvent(new HouseUpdated(houseId, updated.version()));
        return updated;
    }

    static String etag(House house) {
        return "\"" + house.version() + "\"";
    }

    private void checkAddress(UUID userId, UUID except, HouseInput input, String street, String number,
            String complement) {
        if (input.street() == null || input.number() == null) return;
        if (jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM house h JOIN house_membership m ON h.id = m.house_id
                    WHERE m.user_id = :userId AND h.street_key = :street AND h.number_key = :number
                        AND h.complement_key = :complement AND h.id IS DISTINCT FROM CAST(:except AS uuid)
                )
                """).param("userId", userId).param("street", street).param("number", number)
                .param("complement", complement).param("except", except).query(Boolean.class).single()) {
            throw HouseProblem.duplicateAddress();
        }
    }

    UUID identity(OidcUser principal) {
        return identities.resolve(principal);
    }

    record HouseUpdated(UUID houseId, long version) {}

    record House(UUID id, String name, String street, String number, String complement, long version) {}
}
