package br.com.housemanager.house;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

import tools.jackson.databind.JsonNode;

record HouseInput(String name, String street, String number, String complement) {
    private static final Set<String> FIELDS = Set.of("name", "street", "number", "complement");

    static HouseInput from(JsonNode body) {
        return merge(body, new HouseInput(null, null, null, null));
    }

    static HouseInput patch(JsonNode body, HouseService.House current) {
        if (body != null && body.isObject() && body.isEmpty()) {
            throw HouseProblem.invalid("Informe pelo menos um campo para atualizar.");
        }
        return merge(body, new HouseInput(current.name(), current.street(), current.number(), current.complement()));
    }

    private static HouseInput merge(JsonNode body, HouseInput current) {
        if (body == null || !body.isObject()
                || body.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))) {
            throw HouseProblem.invalid("Envie somente os campos de cadastro da casa.");
        }
        String name = field(body, "name", current.name());
        if (name == null) {
            throw HouseProblem.invalid("Informe o nome da casa.");
        }
        return new HouseInput(name, field(body, "street", current.street()), field(body, "number", current.number()),
                field(body, "complement", current.complement()));
    }

    private static String field(JsonNode body, String key, String previous) {
        JsonNode value = body.path(key);
        if (value.isMissingNode()) return previous;
        if (value.isNull()) {
            return null;
        }
        if (!value.isTextual() || value.asText().contains("\u0000")) {
            throw HouseProblem.invalid("Valor inválido no campo " + key + ".");
        }
        String text = value.asText().replaceAll("(?U)^\\s+|\\s+$", "");
        return text.isEmpty() ? null : text;
    }

    static String addressKey(String value) {
        return value == null ? "" : Normalizer.normalize(value, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .replaceAll("(?U)\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }
}
