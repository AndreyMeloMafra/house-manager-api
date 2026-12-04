package br.com.housemanager.task;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

record TaskInput(String title, String room, String description, Integer repeatEveryDays, LocalDate dueOn,
        List<UUID> assigneeIds) {
    private static final Set<String> FIELDS =
            Set.of("title", "room", "description", "repeatEveryDays", "dueOn", "assigneeIds");

    static TaskInput parse(JsonNode body) {
        if (body == null || !body.isObject() || body.properties().stream().anyMatch(p -> !FIELDS.contains(p.getKey()))) {
            throw TaskProblem.invalid("Envie somente os campos de cadastro da tarefa.");
        }
        String title = text(body, "title");
        if (title == null) throw TaskProblem.invalid("Informe o título da tarefa.");
        return new TaskInput(title, text(body, "room"), text(body, "description"),
                frequency(body.path("repeatEveryDays")), dueDate(text(body, "dueOn")), assignees(body.path("assigneeIds")));
    }

    static TaskInput patch(JsonNode body, TaskService.Task current) {
        if (body == null || !body.isObject() || body.isEmpty()
                || body.properties().stream().anyMatch(property -> !FIELDS.contains(property.getKey()))) {
            throw TaskProblem.invalid("Informe os campos da tarefa que deseja alterar.");
        }
        var fields = JsonNodeFactory.instance.objectNode();
        fields.put("title", current.title());
        if (current.room() != null) fields.put("room", current.room());
        if (current.description() != null) fields.put("description", current.description());
        if (current.repeatEveryDays() != null) fields.put("repeatEveryDays", current.repeatEveryDays());
        if (current.nextDueOn() != null) fields.put("dueOn", current.nextDueOn().toString());
        var assignees = fields.putArray("assigneeIds");
        current.assigneeIds().forEach(id -> assignees.add(id.toString()));
        body.properties().forEach(property -> {
            String key = property.getKey();
            if (property.getValue().isNull() && Set.of("room", "description", "repeatEveryDays", "dueOn").contains(key)) {
                fields.remove(key);
            } else {
                fields.set(key, property.getValue());
            }
        });
        return parse(fields);
    }

    private static String text(JsonNode body, String name) {
        JsonNode field = body.path(name);
        if (field.isMissingNode()) return null;
        if (!field.isTextual() || field.asText().indexOf(0) >= 0) {
            throw TaskProblem.invalid("Confira os campos de texto da tarefa.");
        }
        String value = field.asText().replaceAll("(?U)^\\s+|\\s+$", "");
        if (value.isEmpty()) throw TaskProblem.invalid(name.equals("title")
                ? "Informe o título da tarefa." : "Remova os campos opcionais vazios.");
        return value;
    }

    private static Integer frequency(JsonNode field) {
        if (field.isMissingNode()) return null;
        if (!field.isIntegralNumber() || !field.canConvertToInt() || field.asInt() < 1) {
            throw TaskProblem.invalid("Informe a frequência em dias inteiros positivos.");
        }
        return field.asInt();
    }

    private static LocalDate dueDate(String value) {
        return value == null ? null : parseDate(value, "Informe um prazo válido.");
    }

    static LocalDate parseDate(String value, String error) {
        try {
            LocalDate date = LocalDate.parse(value);
            if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {
            // A mensagem abaixo cobre qualquer data inválida.
        }
        throw TaskProblem.invalid(error);
    }

    private static List<UUID> assignees(JsonNode field) {
        if (field.isMissingNode()) return List.of();
        if (!field.isArray()) throw TaskProblem.invalid("Selecione os responsáveis da casa.");
        Set<UUID> ids = new LinkedHashSet<>();
        for (JsonNode value : field) {
            UUID id;
            try {
                if (!value.isTextual()) throw new IllegalArgumentException();
                id = UUID.fromString(value.asText());
            } catch (IllegalArgumentException failure) {
                throw TaskProblem.invalid("Selecione responsáveis válidos.");
            }
            if (!id.toString().equalsIgnoreCase(value.asText()) || !ids.add(id)) {
                throw TaskProblem.invalid("Selecione responsáveis distintos da casa.");
            }
        }
        return List.copyOf(ids);
    }
}
