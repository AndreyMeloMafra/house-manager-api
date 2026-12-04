package br.com.housemanager.house;

import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class HouseService {
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;

    HouseService(JdbcClient jdbc, UserIdentityRepository identities) {
        this.jdbc = jdbc;
        this.identities = identities;
    }

    @Transactional
    public House create(OidcUser principal, HouseInput input) {
        // The identity upsert holds the user row lock through commit, serializing address checks per user.
        UUID userId = identity(principal);
        String streetKey = HouseInput.addressKey(input.street());
        String numberKey = HouseInput.addressKey(input.number());
        String complementKey = HouseInput.addressKey(input.complement());
        if (input.street() != null && input.number() != null && jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM house h JOIN house_membership m ON h.id = m.house_id
                    WHERE m.user_id = :userId AND h.street_key = :street AND h.number_key = :number
                        AND h.complement_key = :complement
                )
                """).param("userId", userId).param("street", streetKey).param("number", numberKey)
                .param("complement", complementKey).query(Boolean.class).single()) {
            throw HouseProblem.duplicateAddress();
        }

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

    private UUID identity(OidcUser principal) {
        return identities.findOrCreate(principal.getIssuer().toString(), principal.getSubject());
    }

    record House(UUID id, String name, String street, String number, String complement, long version) {}
}
