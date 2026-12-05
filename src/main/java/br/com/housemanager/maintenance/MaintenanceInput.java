package br.com.housemanager.maintenance;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

record MaintenanceInput(String title, String description, String location, UUID responsibleId, LocalDate plannedOn, Integer repeatDays) {
    private static final Set<String> FIELDS = Set.of("title", "description", "location", "responsibleId", "plannedOn", "repeatDays");

    private static final Set<String> PATCH_FIELDS = Set.of("title", "description", "location",
            "responsibleId", "plannedOn", "status", "repeatDays", "reopenReason");

    static void validatePatch(JsonNode body) {
        if (body == null || !body.isObject() || body.isEmpty()
                || body.properties().stream().anyMatch(field -> !PATCH_FIELDS.contains(field.getKey()))) {
            throw MaintenanceProblem.invalid("Confira os campos enviados para a manutenção.");
        }
    }

    static MaintenanceInput edit(JsonNode body, MaintenanceService.Occurrence current) {
        String title = body.has("title") ? text(body, "title") : current.title();
        return new MaintenanceInput(title, optional(body, "description", current.description()),
                optional(body, "location", current.location()),
                body.has("responsibleId") ? responsible(nullableText(body, "responsibleId")) : current.responsibleId(),
                body.has("plannedOn") ? date(nullableText(body, "plannedOn")) : current.plannedOn(),
                body.has("repeatDays") ? repeat(body) : current.repeatDays());
    }

    private static String optional(JsonNode body, String key, String current) {
        return body.has(key) ? nullableText(body, key) : current;
    }

    private static String nullableText(JsonNode body, String key) {
        return body.path(key).isNull() ? null : text(body, key);
    }

    static String nextState(JsonNode body, String current) {
        if (body.has("reopenReason")) {
            if (!"OPEN".equals(body.path("status").asText()) || !"COMPLETED".equals(current)) throw MaintenanceProblem.invalidTransition();
            reason(body);
            return "OPEN";
        }
        if (!body.has("status")) return current;
        String requested = text(body, "status");
        if (!Set.of("OPEN", "IN_PROGRESS", "COMPLETED").contains(requested)) {
            throw MaintenanceProblem.invalid("Informe um estado de manutenção válido.");
        }
        if (current.equals("OPEN") && requested.equals("IN_PROGRESS")
                || current.equals("IN_PROGRESS") && requested.equals("COMPLETED")) return requested;
        throw MaintenanceProblem.invalidTransition();
    }

    static MaintenanceInput parse(JsonNode body) {
        if (body == null || !body.isObject() || body.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))) {
            throw MaintenanceProblem.invalid("Confira os campos enviados para a manutenção.");
        }
        String title = text(body, "title");
        if (title == null) throw MaintenanceProblem.invalid("Informe o título da manutenção.");
        return new MaintenanceInput(title, text(body, "description"), text(body, "location"),
                responsible(text(body, "responsibleId")), date(text(body, "plannedOn")), repeat(body));
    }

    static String reason(JsonNode body) {
        return text(body, "reopenReason");
    }

    private static Integer repeat(JsonNode body) {
        var value = body.path("repeatDays");
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1 || value.asInt() > 3650) {
            throw MaintenanceProblem.invalid("Informe um intervalo de 1 a 3650 dias.");
        }
        return value.asInt();
    }

    private static String text(JsonNode body, String key) {
        JsonNode node = body.path(key);
        if (node.isMissingNode()) return null;
        if (node.isTextual()) {
            String value = node.asText().replaceAll("(?U)^\\s+|\\s+$", "");
            if (!value.isEmpty() && value.indexOf(0) < 0) return value;
        }
        throw MaintenanceProblem.invalid(key.equals("title") ? "Informe o título da manutenção."
                : "Preencha os campos opcionais com valores válidos ou deixe-os vazios.");
    }

    private static UUID responsible(String value) {
        if (value == null) return null;
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) return id;
        } catch (IllegalArgumentException ignored) {
            // A mensagem de domínio também cobre identificadores malformados.
        }
        throw MaintenanceProblem.invalid("Selecione um morador válido.");
    }

    private static LocalDate date(String value) {
        if (value == null) return null;
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {
            // A mensagem de domínio também cobre datas malformadas.
        }
        throw MaintenanceProblem.invalid("Informe uma data planejada válida.");
    }
}
