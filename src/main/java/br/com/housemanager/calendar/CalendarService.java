package br.com.housemanager.calendar;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Arrays;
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
public class CalendarService {
    private static final String SELECT = """
            SELECT e.*, ARRAY(SELECT p.user_id FROM calendar_event_participant p
                WHERE p.event_id = e.id ORDER BY p.user_id) AS participant_ids
            FROM calendar_event e
            """;
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher publisher;

    CalendarService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.publisher = publisher;
    }

    Week list(OidcUser principal, UUID house, String weekStart) {
        UUID actor = identities.resolve(principal);
        ZoneId zone = ZoneId.of(membership(house, actor).timeZone());
        LocalDate start = CalendarInput.day(weekStart);
        if (start.getDayOfWeek() != DayOfWeek.MONDAY) throw CalendarProblem.invalid("Selecione a segunda-feira da semana.");
        LocalDate end = start.plusWeeks(1);
        List<Event> events = jdbc.sql(SELECT + """
                WHERE e.house_id = :house AND (e.visibility = 'HOUSEHOLD' OR e.created_by = :actor)
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = e.house_id AND m.user_id = :actor)
                AND ((e.all_day AND e.starts_on < :end AND e.ends_on_exclusive > :start)
                    OR (NOT e.all_day AND e.starts_at < :until AND e.ends_at > :since))
                ORDER BY COALESCE(e.starts_on, (e.starts_at AT TIME ZONE :zone)::date),
                    e.starts_at NULLS FIRST, e.id
                """).param("house", house).param("actor", actor).param("start", start).param("end", end)
                .param("zone", zone.getId()).param("since", start.atStartOfDay(zone).toOffsetDateTime())
                .param("until", end.atStartOfDay(zone).toOffsetDateTime()).query(CalendarService::event).list();
        return new Week(zone.getId(), events);
    }

    public Today today(OidcUser principal, UUID house) {
        UUID actor = identities.resolve(principal);
        ZoneId zone = ZoneId.of(membership(house, actor).timeZone());
        LocalDate date = LocalDate.now(zone);
        var since = date.atStartOfDay(zone).toOffsetDateTime();
        var until = date.plusDays(1).atStartOfDay(zone).toOffsetDateTime();
        Week week = list(principal, house, date.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString());
        var today = week.events().stream().filter(event -> event.allDay()
                ? !event.startsOn().isAfter(date) && event.endsOnExclusive().isAfter(date)
                : event.startsAt().isBefore(until) && event.endsAt().isAfter(since)).toList();
        return new Today(date, zone.getId(), today);
    }

    public record Today(LocalDate date, String timeZone, List<Event> events) {}

    @Transactional
    public Event create(OidcUser principal, UUID house, JsonNode body) {
        UUID actor = authorizeWrite(principal, house);
        var input = CalendarInput.parse(body, null);
        CalendarRecurrence recurrence = CalendarRecurrence.parse(body.path("recurrence"));
        List<CalendarInput> occurrences = recurrence == null ? List.of(input)
                : recurrence.occurrences(input, ZoneId.of(membership(house, actor).timeZone()));
        String frequency = recurrence == null ? null : recurrence.frequency().name();
        UUID first = insert(house, actor, occurrences.getFirst(), frequency);
        for (var occurrence : occurrences.subList(1, occurrences.size())) insert(house, actor, occurrence, frequency);
        changed(house, actor, input.visibility(), input.visibility());
        return find(house, first);
    }

    private UUID insert(UUID house, UUID actor, CalendarInput input, String frequency) {
        UUID id = UUID.randomUUID();
        write(jdbc.sql("""
                INSERT INTO calendar_event (id, house_id, created_by, title, kind, visibility, status,
                    all_day, starts_at, ends_at, starts_on, ends_on_exclusive, recurrence_frequency)
                VALUES (:id, :house, :actor, :title, :kind, :visibility, :status, :allDay, :start, :end, :startDay, :endDay, :frequency)
                """).param("actor", actor).param("frequency", frequency), house, id, input);
        replaceParticipants(house, id, input.participantIds());
        return id;
    }

    @Transactional
    public Event update(OidcUser principal, UUID house, UUID id, JsonNode body) {
        UUID actor = authorizeWrite(principal, house);
        Event current = owned(house, id, actor);
        var input = CalendarInput.parse(body, current);
        if (body.size() == 1 && body.has("status") && current.status().equals(input.status())) return current;
        write(jdbc.sql("""
                UPDATE calendar_event SET title = :title, kind = :kind, visibility = :visibility, status = :status, all_day = :allDay,
                    starts_at = :start, ends_at = :end, starts_on = :startDay, ends_on_exclusive = :endDay
                WHERE house_id = :house AND id = :id
                """), house, id, input);
        if (body.has("participantIds")) replaceParticipants(house, id, input.participantIds());
        changed(house, actor, current.visibility(), input.visibility());
        return find(house, id);
    }

    @Transactional
    public void delete(OidcUser principal, UUID house, UUID id) {
        UUID actor = authorizeWrite(principal, house);
        Event current = owned(house, id, actor);
        jdbc.sql("DELETE FROM calendar_event WHERE house_id = :house AND id = :id")
                .param("house", house).param("id", id).update();
        changed(house, actor, current.visibility(), current.visibility());
    }

    UUID authorizeAdult(OidcUser principal, UUID house) {
        UUID actor = identities.resolve(principal);
        requireAdult(membership(house, actor).role());
        return actor;
    }

    UUID authorizeWrite(OidcUser principal, UUID house) {
        UUID actor = identities.resolve(principal);
        membership(house, actor);
        jdbc.sql("SELECT id FROM house WHERE id = :house FOR UPDATE").param("house", house).query(UUID.class)
                .optional().orElseThrow(CalendarProblem::unavailable);
        requireAdult(membership(house, actor).role());
        return actor;
    }

    private static void requireAdult(String role) {
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) throw CalendarProblem.forbidden();
    }

    Membership membership(UUID house, UUID actor) {
        return jdbc.sql("""
                SELECT m.role, h.time_zone FROM house_membership m JOIN house h ON h.id = m.house_id
                WHERE m.house_id = :house AND m.user_id = :actor
                """).param("house", house).param("actor", actor).query(Membership.class).optional()
                .orElseThrow(CalendarProblem::unavailable);
    }

    private Event owned(UUID house, UUID id, UUID actor) {
        Event current = find(house, id);
        if (current.createdBy().equals(actor)) return current;
        if (current.visibility().equals("PERSONAL")) throw CalendarProblem.unavailable();
        throw CalendarProblem.forbidden();
    }

    Event find(UUID house, UUID id) {
        return jdbc.sql(SELECT + " WHERE e.house_id = :house AND e.id = :id")
                .param("house", house).param("id", id).query(CalendarService::event).optional()
                .orElseThrow(CalendarProblem::unavailable);
    }

    private void write(JdbcClient.StatementSpec sql, UUID house, UUID id, CalendarInput input) {
        sql.param("house", house).param("id", id).param("title", input.title()).param("kind", input.kind())
                .param("visibility", input.visibility()).param("status", input.status()).param("allDay", input.allDay())
                .param("start", input.startsAt()).param("end", input.endsAt())
                .param("startDay", input.startsOn()).param("endDay", input.endsOnExclusive()).update();
    }

    private void replaceParticipants(UUID house, UUID id, List<UUID> participants) {
        jdbc.sql("DELETE FROM calendar_event_participant WHERE event_id = :id").param("id", id).update();
        if (participants.isEmpty()) return;
        int count = jdbc.sql("""
                INSERT INTO calendar_event_participant (house_id, event_id, user_id)
                SELECT house_id, :event, user_id FROM house_membership WHERE house_id = :house AND user_id IN (:users)
                """).param("event", id).param("house", house).param("users", participants).update();
        if (count != participants.size()) throw CalendarProblem.invalid("Selecione participantes com vínculo ativo na casa.");
    }

    void changed(UUID house, UUID actor, String previous, String current) {
        boolean personal = previous.equals("PERSONAL") && current.equals("PERSONAL");
        publisher.publishEvent(new CalendarChanged(house, personal ? actor : null));
    }

    private static Event event(ResultSet row, int index) throws SQLException {
        List<UUID> participants = Arrays.stream((Object[]) row.getArray("participant_ids").getArray())
                .map(value -> UUID.fromString(value.toString())).toList();
        return new Event(row.getObject("id", UUID.class), row.getString("title"), row.getString("kind"),
                row.getString("visibility"), row.getString("status"), row.getBoolean("all_day"), row.getObject("starts_at", OffsetDateTime.class),
                row.getObject("ends_at", OffsetDateTime.class), row.getObject("starts_on", LocalDate.class),
                row.getObject("ends_on_exclusive", LocalDate.class), participants, row.getObject("created_by", UUID.class),
                row.getString("source"), row.getString("recurrence_frequency"));
    }

    record Membership(String role, String timeZone) {}
    record Week(String timeZone, List<Event> events) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Event(UUID id, String title, String kind, String visibility, String status, boolean allDay, OffsetDateTime startsAt,
            OffsetDateTime endsAt, LocalDate startsOn, LocalDate endsOnExclusive, List<UUID> participantIds,
            UUID createdBy, String source, String recurrenceFrequency) {}
}
