package br.com.housemanager.calendar;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class CalendarImportService {
    private final CalendarService calendar;
    private final JdbcClient jdbc;

    CalendarImportService(CalendarService calendar, JdbcClient jdbc) {
        this.calendar = calendar;
        this.jdbc = jdbc;
    }

    public StoredPreview preview(OidcUser principal, UUID house, String weekStart, byte[] bytes) {
        UUID actor = calendar.authorizeAdult(principal, house);
        LocalDate week = week(weekStart);
        ZoneId zone = ZoneId.of(calendar.membership(house, actor).timeZone());
        var file = IcalendarFile.read(bytes, week, zone);
        return preview(house, actor, week, "ICAL", file.occurrences(), file.skipped());
    }

    StoredPreview connected(OidcUser principal, UUID house, UUID connectionId, String calendarId, String weekStart,
            jakarta.servlet.http.HttpSession session, CalendarConnections connections, CalendarProviderClient provider) {
        UUID actor = calendar.authorizeAdult(principal, house);
        LocalDate week = week(weekStart);
        var connection = connections.active(actor, connectionId, session);
        ZoneId zone = ZoneId.of(calendar.membership(house, actor).timeZone());
        return preview(house, actor, week, connection.provider().name(),
                provider.events(connection.provider(), connection.token(), calendarId, week, zone), null);
    }

    private static LocalDate week(String weekStart) {
        LocalDate week = CalendarInput.day(weekStart);
        if (week == null || week.getDayOfWeek() != DayOfWeek.MONDAY) {
            throw CalendarProblem.invalid("Selecione a segunda-feira da semana.");
        }
        return week;
    }

    private StoredPreview preview(UUID house, UUID actor, LocalDate week, String source,
            List<IcalendarFile.Occurrence> items, Integer skipped) {
        var entries = new LinkedHashMap<UUID, IcalendarFile.Occurrence>();
        var candidates = new ArrayList<Candidate>();
        var seen = new java.util.HashSet<String>();
        for (var item : items) {
            if (!seen.add(item.key())) continue;
            UUID id = UUID.randomUUID();
            entries.put(id, item);
            candidates.add(new Candidate(id, item.title(), item.allDay(), item.startsAt(), item.endsAt(),
                    item.startsOn(), item.endsOnExclusive(), exists(house, actor, source, item.key())));
        }
        var preview = new Preview(UUID.randomUUID(), source, week, OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(10), candidates, skipped);
        return new StoredPreview(house, actor, preview, Map.copyOf(entries));
    }

    @Transactional
    public Result confirm(OidcUser principal, UUID house, UUID id, StoredPreview stored, JsonNode body) {
        UUID actor = calendar.authorizeWrite(principal, house);
        if (stored == null || !stored.house().equals(house) || !stored.actor().equals(actor)
                || !stored.preview().id().equals(id) || !stored.preview().expiresAt().isAfter(OffsetDateTime.now(ZoneOffset.UTC))) {
            throw CalendarProblem.unavailable();
        }
        Map<UUID, String> selected = selection(stored, body);
        var imported = new ArrayList<CalendarService.Event>();
        var duplicates = new ArrayList<UUID>();
        for (var entry : selected.entrySet()) {
            var item = stored.entries().get(entry.getKey());
            insert(house, actor, stored.preview().source(), entry.getValue(), item)
                    .ifPresentOrElse(event -> imported.add(calendar.find(house, event)), () -> duplicates.add(entry.getKey()));
        }
        if (!imported.isEmpty()) {
            String visibility = imported.stream().anyMatch(item -> item.visibility().equals("HOUSEHOLD")) ? "HOUSEHOLD" : "PERSONAL";
            calendar.changed(house, actor, visibility, visibility);
        }
        return new Result(imported, duplicates);
    }

    private static Map<UUID, String> selection(StoredPreview preview, JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1) throw invalidSelection();
        JsonNode values = body.path("selected");
        if (!values.isArray() || values.isEmpty() || values.size() > preview.entries().size()) throw invalidSelection();
        Map<UUID, String> selection = new LinkedHashMap<>();
        for (JsonNode entry : values) {
            if (!entry.isObject() || entry.properties().stream().anyMatch(field ->
                    !field.getKey().equals("candidateId") && !field.getKey().equals("visibility"))) throw invalidSelection();
            UUID id;
            try {
                String value = entry.path("candidateId").asText();
                id = UUID.fromString(value);
                if (!id.toString().equalsIgnoreCase(value)) throw invalidSelection();
            } catch (IllegalArgumentException failure) {
                throw invalidSelection();
            }
            String visibility = entry.has("visibility") ? entry.path("visibility").asText() : "PERSONAL";
            if ((!visibility.equals("PERSONAL") && !visibility.equals("HOUSEHOLD"))
                    || !preview.entries().containsKey(id) || selection.putIfAbsent(id, visibility) != null) {
                throw invalidSelection();
            }
        }
        return selection;
    }

    private boolean exists(UUID house, UUID actor, String source, String key) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM calendar_event
                    WHERE house_id = :house AND created_by = :actor AND source = :source AND source_key = :key)
                """).param("house", house).param("actor", actor).param("source", source).param("key", key)
                .query(Boolean.class).single();
    }

    private java.util.Optional<UUID> insert(UUID house, UUID actor, String source, String visibility, IcalendarFile.Occurrence item) {
        return jdbc.sql("""
                INSERT INTO calendar_event (id, house_id, created_by, title, visibility, source, source_key,
                    all_day, starts_at, ends_at, starts_on, ends_on_exclusive)
                VALUES (:id, :house, :actor, :title, :visibility, :source, :key, :allDay, :start, :end, :from, :until)
                ON CONFLICT (house_id, created_by, source, source_key) WHERE source_key IS NOT NULL DO NOTHING
                RETURNING id
                """).param("id", UUID.randomUUID()).param("house", house).param("actor", actor)
                .param("title", item.title()).param("visibility", visibility).param("source", source).param("key", item.key())
                .param("allDay", item.allDay()).param("start", item.startsAt()).param("end", item.endsAt())
                .param("from", item.startsOn()).param("until", item.endsOnExclusive()).query(UUID.class).optional();
    }

    private static CalendarProblem invalidSelection() {
        return CalendarProblem.invalid("Selecione compromissos válidos da prévia.");
    }

    record StoredPreview(UUID house, UUID actor, Preview preview, Map<UUID, IcalendarFile.Occurrence> entries) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Preview(UUID id, String source, LocalDate weekStart, OffsetDateTime expiresAt,
            List<Candidate> candidates, Integer skipped) {}
    record Result(List<CalendarService.Event> imported, List<UUID> alreadyImportedCandidateIds) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Candidate(UUID id, String title, boolean allDay, OffsetDateTime startsAt, OffsetDateTime endsAt,
            LocalDate startsOn, LocalDate endsOnExclusive, boolean alreadyImported) {}
}
