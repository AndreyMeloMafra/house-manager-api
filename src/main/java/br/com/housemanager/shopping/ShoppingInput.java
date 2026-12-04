package br.com.housemanager.shopping;

import java.math.BigDecimal;
import java.util.Set;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

record ShoppingInput(String name, BigDecimal quantity, String unit, String category, String priority,
        boolean recurring, Integer replenishmentDays, Long estimatedAmountMinor, String notes) {
    private static final Set<String> FIELDS = Set.of("name", "quantity", "unit", "category", "priority",
            "recurring", "replenishmentDays", "estimatedAmountMinor", "notes");

    static ShoppingInput parse(JsonNode body) {
        if (body == null || !body.isObject() || body.properties().stream().anyMatch(p -> !FIELDS.contains(p.getKey()))) {
            throw ShoppingProblem.invalid("Envie somente os campos de cadastro do item.");
        }
        String name = text(body, "name");
        if (name == null) throw ShoppingProblem.invalid("Informe o nome do item.");
        String priority = text(body, "priority");
        if (priority != null && !Set.of("LOW", "MEDIUM", "HIGH").contains(priority)) {
            throw ShoppingProblem.invalid("Selecione uma prioridade válida.");
        }

        JsonNode recurringValue = body.path("recurring");
        if (!recurringValue.isMissingNode() && !recurringValue.isBoolean()) {
            throw ShoppingProblem.invalid("Selecione um tipo de compra válido.");
        }
        boolean recurring = recurringValue.asBoolean(false);
        Long days = whole(body, "replenishmentDays", "Informe o prazo em dias inteiros positivos.");
        if (recurring && (days == null || days <= 0 || days > Integer.MAX_VALUE)) {
            throw ShoppingProblem.invalid("Informe o prazo em dias inteiros positivos.");
        }
        if (!recurring && days != null) throw ShoppingProblem.invalid("Compra esporádica não tem prazo de reposição.");

        Long amount = whole(body, "estimatedAmountMinor", "Informe um valor estimado válido.");
        if (amount != null && amount < 0) throw ShoppingProblem.invalid("Informe um valor estimado válido.");
        BigDecimal quantity = quantity(body.path("quantity"));
        return new ShoppingInput(name, quantity, text(body, "unit"), text(body, "category"), priority,
                recurring, days == null ? null : days.intValue(), amount, text(body, "notes"));
    }

    static Patch patch(JsonNode body, ShoppingService.Item item) {
        if (body == null || !body.isObject() || body.isEmpty()) {
            throw ShoppingProblem.invalid("Informe ao menos um campo para alterar.");
        }
        String status = body.has("status") ? text(body, "status") : item.status();
        if (!Set.of("TO_BUY", "PURCHASED").contains(status)) {
            throw ShoppingProblem.invalid("Informe um status válido.");
        }
        var merged = JsonNodeFactory.instance.objectNode();
        merged.put("name", item.name());
        merged.put("quantity", item.quantity());
        merged.put("unit", item.unit());
        merged.put("category", item.category());
        merged.put("priority", item.priority());
        merged.put("recurring", item.recurring());
        merged.put("replenishmentDays", item.replenishmentDays());
        merged.put("estimatedAmountMinor", item.estimatedAmountMinor());
        merged.put("notes", item.notes());
        merged.properties().removeIf(property -> property.getValue().isNull());
        if (body.path("recurring").isBoolean() && !body.path("recurring").asBoolean()) {
            merged.remove("replenishmentDays");
        }
        body.properties().forEach(property -> {
            if (!property.getKey().equals("status")) merged.set(property.getKey(), property.getValue());
        });
        return new Patch(parse(merged), status);
    }

    record Patch(ShoppingInput input, String status) {}

    private static String text(JsonNode body, String key) {
        JsonNode value = body.path(key);
        if (value.isMissingNode()) return null;
        if (!value.isTextual() || value.asText().indexOf(0) >= 0) {
            throw ShoppingProblem.invalid("Preencha os campos de texto com valores válidos.");
        }
        String trimmed = value.asText().replaceAll("(?U)^\\s+|\\s+$", "");
        if (trimmed.isEmpty()) {
            if (key.equals("name")) throw ShoppingProblem.invalid("Informe o nome do item.");
            throw ShoppingProblem.invalid("Remova os campos opcionais vazios da solicitação.");
        }
        return trimmed;
    }

    private static Long whole(JsonNode body, String key, String message) {
        JsonNode value = body.path(key);
        if (value.isMissingNode()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong()) throw ShoppingProblem.invalid(message);
        return value.asLong();
    }

    private static BigDecimal quantity(JsonNode value) {
        if (value.isMissingNode()) return null;
        if (!value.isNumber()) throw ShoppingProblem.invalid("Informe uma quantidade maior que zero.");
        BigDecimal quantity = value.decimalValue();
        if (quantity.signum() <= 0 || quantity.scale() > 16383 || (long) quantity.precision() - quantity.scale() > 131072) {
            throw ShoppingProblem.invalid("Informe uma quantidade maior que zero em formato válido.");
        }
        return quantity;
    }
}
