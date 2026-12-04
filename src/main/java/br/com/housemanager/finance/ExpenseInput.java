package br.com.housemanager.finance;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

record ExpenseInput(String description, String kind, String category, UUID responsibleId,
        boolean shared, long amountMinor, LocalDate dueOn) {
    private static final Set<String> FIELDS =
            Set.of("description", "kind", "category", "responsibleId", "shared", "amountMinor", "dueOn");

    static ExpenseInput parse(JsonNode body, ExpenseInput current) {
        if (body == null || !body.isObject() || body.isEmpty()
                || body.properties().stream().anyMatch(property -> !FIELDS.contains(property.getKey()))) {
            throw FinanceProblem.invalid("Confira os campos enviados para a despesa.");
        }
        String description = text(body.path("description"), current == null ? null : current.description());
        String kind = text(body.path("kind"), current == null ? null : current.kind());
        String category = text(body.path("category"), current == null ? null : current.category());
        UUID responsible = responsible(body.path("responsibleId"), current);
        JsonNode shared = body.path("shared");
        JsonNode amount = body.path("amountMinor");
        if ((!shared.isBoolean() && !(shared.isMissingNode() && current != null))
                || (!(amount.isIntegralNumber() && amount.canConvertToLong() && amount.asLong() >= 0)
                    && !(amount.isMissingNode() && current != null))) {
            throw FinanceProblem.invalid("Informe se a despesa é compartilhada e um valor válido em centavos.");
        }
        if (!kind.equals("FIXED") && !kind.equals("VARIABLE")) {
            throw FinanceProblem.invalid("Selecione o tipo da despesa.");
        }
        JsonNode due = body.path("dueOn");
        LocalDate dueOn = due.isMissingNode() ? (current == null ? null : current.dueOn())
                : due.isNull() && current != null ? null : date(due, "Informe uma data de vencimento válida.");
        return new ExpenseInput(description, kind, category, responsible,
                shared.isMissingNode() ? current.shared() : shared.asBoolean(),
                amount.isMissingNode() ? current.amountMinor() : amount.asLong(), dueOn);
    }

    private static String text(JsonNode node, String fallback) {
        if (node.isMissingNode() && fallback != null) return fallback;
        if (node.isTextual()) {
            String value = node.asText().replaceAll("(?U)^\\s+|\\s+$", "");
            if (!value.isEmpty() && value.indexOf(0) < 0) return value;
        }
        throw FinanceProblem.invalid("Preencha a descrição, o tipo e a categoria.");
    }

    private static UUID responsible(JsonNode node, ExpenseInput current) {
        if (node.isMissingNode() && current != null) return current.responsibleId();
        if (node.isTextual()) {
            try {
                UUID id = UUID.fromString(node.asText());
                if (id.toString().equalsIgnoreCase(node.asText())) return id;
            } catch (IllegalArgumentException ignored) {
                // Use a mensagem de domínio para qualquer identificador inválido.
            }
        }
        throw FinanceProblem.invalid("Selecione um morador responsável pelo pagamento.");
    }

    static LocalDate date(JsonNode node, String message) {
        if (node.isTextual()) {
            try {
                LocalDate date = LocalDate.parse(node.asText());
                if (date.getYear() >= 1 && date.getYear() <= 9999) return date;
            } catch (DateTimeParseException ignored) {
                // Use a mensagem de domínio para qualquer data inválida.
            }
        }
        throw FinanceProblem.invalid(message);
    }
}
