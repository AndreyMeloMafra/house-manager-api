package br.com.housemanager.member;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class InvitationService {
    private static final Set<String> ROLES = Set.of("RESIDENT", "CHILD_RESIDENT", "VISITOR");
    private static final Set<String> SENDERS = Set.of("CREATOR_RESIDENT", "RESIDENT");
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final InvitationMailer mailer;
    private final ApplicationEventPublisher events;

    InvitationService(JdbcClient jdbc, UserIdentityRepository identities, InvitationMailer mailer,
            ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.mailer = mailer;
        this.events = events;
    }

    @Transactional
    public Invite create(OidcUser principal, UUID houseId, JsonNode body) {
        UUID actor = identities.resolve(principal);
        String houseName = lockHouse(houseId);
        if (!SENDERS.contains(role(actor, houseId))) throw InvitationProblem.forbidden();
        if (body == null || !body.isObject() || body.size() != 2 || !body.path("role").isTextual()
                || !body.path("recipientEmail").isTextual()) {
            throw InvitationProblem.invalid("Informe o e-mail do destinatário e o papel inicial.");
        }
        String role = body.path("role").asText();
        if (!ROLES.contains(role)) throw InvitationProblem.invalid("Escolha um papel inicial válido.");
        String email = validateEmail(body.path("recipientEmail").asText());
        ensureNotMember(houseId, email);
        OffsetDateTime now = now();
        jdbc.sql("""
                UPDATE house_invitation SET status = 'EXPIRED'
                WHERE house_id = :houseId AND recipient_email = :email AND status = 'PENDING' AND expires_at <= :now
                """).param("houseId", houseId).param("email", email).param("now", now).update();
        return issue(actor, houseId, houseName, email, role, now);
    }

    public List<SentInvite> sent(OidcUser principal, UUID houseId) {
        UUID actor = identities.resolve(principal);
        if (!SENDERS.contains(role(actor, houseId))) throw InvitationProblem.forbidden();
        return jdbc.sql("""
                SELECT id, recipient_email, role,
                    CASE WHEN status = 'PENDING' AND expires_at <= :now THEN 'EXPIRED' ELSE status END AS status,
                    expires_at FROM house_invitation WHERE house_id = :houseId
                ORDER BY created_at DESC, id
                """).param("houseId", houseId).param("now", now()).query(SentInvite.class).list();
    }

    @Transactional
    public Invite resend(OidcUser principal, UUID houseId, UUID id) {
        UUID actor = identities.resolve(principal);
        String houseName = lockHouse(houseId);
        if (!SENDERS.contains(role(actor, houseId))) throw InvitationProblem.forbidden();
        Entry invitation = jdbc.sql("""
                SELECT house_id, recipient_email, role, status, expires_at, created_by_user_id, accepted_by_user_id
                FROM house_invitation WHERE house_id = :houseId AND id = :id FOR UPDATE
                """).param("houseId", houseId).param("id", id).query(Entry.class).optional()
                .orElseThrow(InvitationProblem::unavailable);
        if (!"PENDING".equals(invitation.status()) && !"EXPIRED".equals(invitation.status())) {
            throw InvitationProblem.conflict("Somente convites pendentes ou expirados podem ser reenviados.");
        }
        ensureNotMember(houseId, invitation.recipientEmail());

        jdbc.sql("UPDATE house_invitation SET status = 'SUPERSEDED' WHERE id = :id")
                .param("id", id).update();
        return issue(actor, houseId, houseName, invitation.recipientEmail(), invitation.role(), now());
    }

    private void ensureNotMember(UUID houseId, String email) {
        if (jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM house_membership m JOIN app_user u ON u.id = m.user_id
                    WHERE m.house_id = :houseId AND u.verified_email = :email)
                """).param("houseId", houseId).param("email", email).query(Boolean.class).single()) {
            throw InvitationProblem.conflict("Essa pessoa já está vinculada à casa.");
        }
    }

    private Invite issue(UUID actor, UUID houseId, String houseName, String email, String role, OffsetDateTime now) {
        UUID id = UUID.randomUUID();
        OffsetDateTime expiresAt = now.plusDays(7);
        int inserted = jdbc.sql("""
                INSERT INTO house_invitation (id, house_id, recipient_email, role, created_by_user_id, status, expires_at)
                VALUES (:id, :houseId, :email, :role, :actor, 'PENDING', :expiresAt)
                ON CONFLICT (house_id, recipient_email) WHERE status = 'PENDING' DO NOTHING
                """).param("id", id).param("houseId", houseId).param("email", email).param("role", role)
                .param("actor", actor).param("expiresAt", expiresAt).update();
        if (inserted == 0) throw InvitationProblem.conflict("Já existe um convite pendente para esse e-mail.");
        mailer.send(email, houseName, id);
        return new Invite(id, houseId, role, "PENDING", expiresAt);
    }

    public Preview preview(OidcUser principal, UUID id) {
        Entry entry = recipient(principal, id, false);
        ensurePending(entry);
        return jdbc.sql("""
                SELECT h.name AS house_name, COALESCE(u.display_name, 'Um morador') AS sender_name,
                    i.role, i.expires_at FROM house_invitation i JOIN house h ON h.id = i.house_id
                    JOIN app_user u ON u.id = i.created_by_user_id WHERE i.id = :id
                """).param("id", id).query(Preview.class).optional().orElseThrow(InvitationProblem::unavailable);
    }

    @Transactional
    public Member accept(OidcUser principal, UUID id) {
        UUID user = identities.resolve(principal);
        Entry beforeLock = recipient(principal, id, false);
        lockHouse(beforeLock.houseId());
        Entry invitation = recipient(principal, id, true);
        if ("ACCEPTED".equals(invitation.status()) && user.equals(invitation.acceptedByUserId())) {
            return member(user, invitation.houseId()).orElseThrow(InvitationService::noLongerPending);
        }
        ensurePending(invitation);
        int added = jdbc.sql("""
                INSERT INTO house_membership (house_id, user_id, role, created_by_user_id)
                VALUES (:house, :user, :role, :actor)
                ON CONFLICT (house_id, user_id) DO NOTHING
                """).param("house", invitation.houseId()).param("user", user).param("role", invitation.role())
                .param("actor", invitation.createdByUserId()).update();
        if (added == 0) throw InvitationProblem.conflict("Essa conta já está vinculada à casa.");
        jdbc.sql("UPDATE house_invitation SET status = 'ACCEPTED', accepted_by_user_id = :user WHERE id = :id")
                .param("user", user).param("id", id).update();
        return new Member(user, UserIdentityRepository.displayName(principal), invitation.role());
    }

    @Transactional
    public void decline(OidcUser principal, UUID id) {
        Entry beforeLock = recipient(principal, id, false);
        lockHouse(beforeLock.houseId());
        Entry invitation = recipient(principal, id, true);
        ensurePending(invitation);
        jdbc.sql("UPDATE house_invitation SET status = 'DECLINED' WHERE id = :id").param("id", id).update();
    }

    @Transactional
    public Member changeRole(OidcUser principal, UUID houseId, UUID targetId, JsonNode body) {
        UUID actor = identities.resolve(principal);
        lockHouse(houseId);
        if (!SENDERS.contains(role(actor, houseId)) || actor.equals(targetId)) throw InvitationProblem.forbidden();

        if (body == null || !body.isObject() || body.size() != 1 || !body.path("role").isTextual()
                || !ROLES.contains(body.path("role").asText())) {
            throw InvitationProblem.invalid("Informe um papel válido. Morador criador é reservado ao criador.");
        }

        Member target = member(targetId, houseId).orElseThrow(InvitationProblem::missingMember);
        if ("VISITOR".equals(target.role())) {
            throw InvitationProblem.conflict("Para promover um visitante, remova o vínculo e envie um novo convite.");
        }
        if (!"CHILD_RESIDENT".equals(target.role()) || !"RESIDENT".equals(body.path("role").asText())) {
            throw InvitationProblem.conflict("A única alteração permitida é de Morador infantil para Morador.");
        }
        int updated = jdbc.sql("""
                UPDATE house_membership SET role = 'RESIDENT'
                WHERE house_id = :house AND user_id = :user AND role = 'CHILD_RESIDENT'
                """).param("house", houseId).param("user", targetId).update();
        if (updated == 0) throw InvitationProblem.conflict("O papel já foi alterado. Atualize a lista de moradores.");
        events.publishEvent(new MemberRoleChanged(houseId, targetId));
        return new Member(target.userId(), target.displayName(), "RESIDENT");
    }

    @Transactional
    public void removeMember(OidcUser principal, UUID houseId, UUID targetId) {
        UUID actor = identities.resolve(principal);
        lockHouse(houseId);
        if (!SENDERS.contains(role(actor, houseId)) || actor.equals(targetId)) throw InvitationProblem.forbidden();

        endMembership(houseId, targetId, member(targetId, houseId).orElseThrow(InvitationProblem::missingMember).role());
    }

    @Transactional
    public void leaveHouse(OidcUser principal, UUID houseId) {
        UUID userId = identities.resolve(principal);
        lockHouse(houseId);
        endMembership(houseId, userId, role(userId, houseId));
    }

    private void endMembership(UUID houseId, UUID targetId, String role) {
        if ("CREATOR_RESIDENT".equals(role)) {
            throw InvitationProblem.conflict("O morador criador permanece vinculado enquanto a casa existir.");
        }
        int removed = jdbc.sql("""
                DELETE FROM house_membership
                WHERE house_id = :house AND user_id = :user AND role <> 'CREATOR_RESIDENT'
                """).param("house", houseId).param("user", targetId).update();
        if (removed == 0) throw InvitationProblem.missingMember();
        events.publishEvent(new MemberRemoved(houseId, targetId));
    }

    public List<Member> list(OidcUser principal, UUID houseId) {
        UUID actor = identities.resolve(principal);
        List<Member> members = jdbc.sql("""
                SELECT m.user_id, COALESCE(u.display_name, 'Morador') AS display_name, m.role
                FROM house_membership m JOIN app_user u ON u.id = m.user_id
                WHERE m.house_id = :houseId AND EXISTS (
                    SELECT 1 FROM house_membership access
                    WHERE access.house_id = :houseId AND access.user_id = :actor
                )
                ORDER BY CASE WHEN m.role = 'CREATOR_RESIDENT' THEN 0 ELSE 1 END, m.created_at, m.user_id
                """).param("houseId", houseId).param("actor", actor).query(Member.class).list();
        if (members.isEmpty()) throw InvitationProblem.unavailable();
        return members;
    }

    private java.util.Optional<Member> member(UUID user, UUID house) {
        return jdbc.sql("""
                SELECT m.user_id, COALESCE(u.display_name, 'Morador') AS display_name, m.role
                FROM house_membership m JOIN app_user u ON u.id = m.user_id
                WHERE m.house_id = :house AND m.user_id = :user
                """).param("house", house).param("user", user).query(Member.class).optional();
    }

    private Entry recipient(OidcUser principal, UUID id, boolean lock) {
        String sql = """
                SELECT house_id, recipient_email, role, status, expires_at, created_by_user_id, accepted_by_user_id
                FROM house_invitation WHERE id = :id
                """;
        Entry entry = jdbc.sql(lock ? sql + " FOR UPDATE" : sql).param("id", id)
                .query(Entry.class).optional().orElseThrow(InvitationProblem::unavailable);
        if (!entry.recipientEmail().equals(UserIdentityRepository.verifiedEmail(principal))) {
            throw InvitationProblem.forbidden();
        }
        return entry;
    }

    private String role(UUID user, UUID houseId) {
        return jdbc.sql("SELECT role FROM house_membership WHERE house_id = :houseId AND user_id = :user")
                .param("houseId", houseId).param("user", user).query(String.class).optional()
                .orElseThrow(InvitationProblem::unavailable);
    }

    private String lockHouse(UUID house) {
        return jdbc.sql("SELECT name FROM house WHERE id = :id FOR UPDATE").param("id", house)
                .query(String.class).optional().orElseThrow(InvitationProblem::unavailable);
    }

    private static void ensurePending(Entry invite) {
        if (!"PENDING".equals(invite.status()) || !invite.expiresAt().isAfter(now())) throw noLongerPending();
    }

    private static InvitationProblem noLongerPending() {
        return InvitationProblem.conflict("O convite expirou ou já foi respondido.");
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static String validateEmail(String raw) {
        String email = raw.strip().toLowerCase(Locale.ROOT);
        try {
            InternetAddress address = new InternetAddress(email, true);
            address.validate();
            if (email.length() <= 254 && email.equals(address.getAddress()) && email.indexOf('@') > 0) return email;
        } catch (AddressException ignored) {
            // Report a domain error without reflecting the submitted address.
        }
        throw InvitationProblem.invalid("Informe um e-mail válido.");
    }

    private record Entry(UUID houseId, String recipientEmail, String role, String status, OffsetDateTime expiresAt,
            UUID createdByUserId, UUID acceptedByUserId) {}
    record Invite(UUID id, UUID houseId, String role, String status, OffsetDateTime expiresAt) {}
    record SentInvite(UUID id, String recipientEmail, String role, String status, OffsetDateTime expiresAt) {}
    record Preview(String houseName, String senderName, String role, OffsetDateTime expiresAt) {}
    record Member(UUID userId, String displayName, String role) {}
}
