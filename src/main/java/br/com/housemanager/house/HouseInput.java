package br.com.housemanager.house;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

import tools.jackson.databind.JsonNode;

record HouseInput(String name, String street, String number, String complement) {
    private static final Set<String> FIELDS = Set.of("name", "street", "number", "complement");

    static HouseInput from(JsonNode body) {
        if (body == null || !body.isObject()
                || body.properties().stream().anyMatch(field -> !FIELDS.contains(field.getKey()))) {
            throw HouseProblem.invalid("Envie somente os campos de cadastro da casa.");
        }
        String name = field(body, "name");
        if (name == null) {
            throw HouseProblem.invalid("Informe o nome da casa.");
        }
        return new HouseInput(name, field(body, "street"), field(body, "number"), field(body, "complement"));
    }

    private static String field(JsonNode body, String key) {
        JsonNode value = body.path(key);
        if (value.isMissingNode() || value.isNull()) {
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
