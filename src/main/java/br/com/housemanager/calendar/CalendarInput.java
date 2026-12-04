package br.com.housemanager.calendar;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

record CalendarInput(String title, String kind, String visibility, String status, boolean allDay, OffsetDateTime startsAt,
        OffsetDateTime endsAt, LocalDate startsOn, LocalDate endsOnExclusive, List<UUID> participantIds) {
    private static final Set<String> COMMON = Set.of("title", "kind", "visibility", "participantIds", "startsAt", "endsAt");
    private static final Set<String> PATCH_FIELDS = Set.of("allDay", "startsOn", "endsOnExclusive", "status");

    static CalendarInput parse(JsonNode body, CalendarService.Event current) {
        boolean editing = current != null;
        if (body == null || !body.isObject() || body.isEmpty() || body.properties().stream().anyMatch(field ->
                !COMMON.contains(field.getKey()) && !(editing && PATCH_FIELDS.contains(field.getKey()))
                        && !(!editing && field.getKey().equals("recurrence")))) {
            throw CalendarProblem.invalid("Confira os campos enviados para o compromisso.");
        }
        String title = text(body, "title", editing ? current.title() : null);
        String kind = text(body, "kind", editing ? current.kind() : null);
        String visibility = text(body, "visibility", editing ? current.visibility() : "PERSONAL");
        if (title == null || !Set.of("PERSONAL", "HOUSEHOLD").contains(visibility)) {
            throw CalendarProblem.invalid("Informe o título e uma visibilidade válida.");
        }
        String status = text(body, "status", editing ? current.status() : "SCHEDULED");
        if (body.has("status") && !status.equals("CANCELLED")) {
            throw CalendarProblem.invalid("Informe um estado de cancelamento válido.");
        }
        boolean allDay = editing && current.allDay();
        if (body.has("allDay")) {
            if (!body.path("allDay").isBoolean()) throw CalendarProblem.invalid("Informe se o compromisso é de dia inteiro.");
            allDay = body.path("allDay").asBoolean();
        }
        List<UUID> participants = body.has("participantIds") ? participants(body.path("participantIds"))
                : editing ? current.participantIds() : List.of();
        if (allDay) {
            LocalDate start = day(text(body, "startsOn", editing ? format(current.startsOn()) : null));
            LocalDate end = day(text(body, "endsOnExclusive", editing ? format(current.endsOnExclusive()) : null));
            if (start == null || end == null || !end.isAfter(start) || body.has("startsAt") || body.has("endsAt")) {
                throw CalendarProblem.invalid("O fim do compromisso deve ser posterior ao início.");
            }
            return new CalendarInput(title, kind, visibility, status, true, null, null, start, end, participants);
        }
        OffsetDateTime start = time(text(body, "startsAt", editing ? format(current.startsAt()) : null));
        OffsetDateTime end = time(text(body, "endsAt", editing ? format(current.endsAt()) : null));
        if (start == null || end == null || !end.isAfter(start) || body.has("startsOn") || body.has("endsOnExclusive")) {
            throw CalendarProblem.invalid("O fim do compromisso deve ser posterior ao início.");
        }
        return new CalendarInput(title, kind, visibility, status, false, start, end, null, null, participants);
    }

    private static String text(JsonNode body, String key, String fallback) {
        if (!body.has(key)) return fallback;
        JsonNode value = body.path(key);
        if (value.isTextual()) {
            String result = value.asText().strip();
            if (!result.isEmpty() && result.indexOf(0) < 0) return result;
        }
        throw CalendarProblem.invalid("Informe um valor válido para os campos do compromisso.");
    }

    private static String format(Object value) {
        return value == null ? null : value.toString();
    }

    static LocalDate day(String value) {
        if (value == null) return null;
        try {
            LocalDate parsed = LocalDate.parse(value);
            if (parsed.getYear() > 0 && parsed.getYear() <= 9999) return parsed;
        } catch (DateTimeParseException ignored) {
            // Reporta o erro no formato da API.
        }
        throw CalendarProblem.invalid("Informe uma data válida.");
    }

    private static OffsetDateTime time(String value) {
        if (value == null) return null;
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(value);
            if (parsed.getYear() > 0 && parsed.getYear() <= 9999) return parsed.truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException ignored) {
            // Reporta o erro no formato da API.
        }
        throw CalendarProblem.invalid("Informe horários válidos com fuso horário.");
    }

    private static List<UUID> participants(JsonNode node) {
        if (!node.isArray()) throw CalendarProblem.invalid("Selecione participantes válidos da casa.");
        Set<UUID> ids = new LinkedHashSet<>();
        for (JsonNode entry : node) {
            String value = entry.asText();
            try {
                UUID id = UUID.fromString(value);
                if (!entry.isTextual() || !id.toString().equalsIgnoreCase(value) || !ids.add(id)) {
                    throw CalendarProblem.invalid("Selecione participantes distintos da casa.");
                }
            } catch (IllegalArgumentException ignored) {
                throw CalendarProblem.invalid("Selecione participantes válidos da casa.");
            }
        }
        return List.copyOf(ids);
    }
}
