package br.com.housemanager.shopping;

import br.com.housemanager.files.CsvRows;
import br.com.housemanager.session.UserIdentityRepository;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.node.JsonNodeFactory;

@RestController
@RequestMapping("/api/v1/houses/{house}/shopping-items/imports")
class ShoppingImport {
    private static final String SESSION_KEY = ShoppingImport.class.getName();
    private static final List<String> FIELDS = List.of("nome", "quantidade", "unidade", "categoria", "prioridade", "tipo de compra",
            "prazo de reposicao", "valor estimado", "observacao", "status de compra");
    private final ShoppingService shopping;
    private final UserIdentityRepository identities;
    private final TransactionTemplate transaction;

    ShoppingImport(ShoppingService shopping, UserIdentityRepository identities, TransactionTemplate transaction) {
        this.shopping = shopping;
        this.identities = identities;
        this.transaction = transaction;
    }

    @PostMapping
    ResponseEntity<Preview> preview(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @RequestParam MultipartFile file,
            @RequestParam(required = false) Integer defaultDays, HttpSession session) {
        UUID actor = identities.resolve(user);
        shopping.checkWrite(house, actor);
        List<CsvRows.Row> rows;
        try {
            rows = CsvRows.read(file);
        } catch (IllegalArgumentException failure) {
            throw ShoppingProblem.invalid(failure.getMessage());
        }
        if (defaultDays != null && defaultDays <= 0) throw ShoppingProblem.invalid("Informe um prazo padrão positivo em dias.");
        if (!rows.isEmpty() && CsvRows.normalize(rows.getFirst().cells().getFirst()).equals("lista de compras")) {
            rows = rows.subList(1, rows.size());
        }
        var headers = rows.isEmpty() ? List.<String>of() : rows.getFirst().cells().stream().map(ShoppingImport::header).toList();
        if (!headers.contains("nome") || FIELDS.stream().anyMatch(field -> Collections.frequency(headers, field) > 1)) {
            throw ShoppingProblem.invalid("Inclua a coluna nome e use cada cabeçalho de item uma única vez.");
        }
        var results = new ArrayList<PreviewRow>();
        var valid = new HashSet<ImportedItem>();
        int ignored = 0;
        for (var row : rows.subList(1, rows.size())) {
            var result = validate(headers, row, defaultDays);
            if (result.item() != null && !valid.add(new ImportedItem(result.item(), result.purchaseStatus()))) {
                result = new PreviewRow(row.line(), "IGNORADA", "linha", "Item repetido no arquivo.", result.item(), result.purchaseStatus());
                ignored++;
            }
            results.add(result);
        }
        var preview = new Preview(UUID.randomUUID(), results, valid.size(), results.size() - valid.size() - ignored, ignored);
        session.setAttribute(SESSION_KEY, new Pending(preview, house, actor));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(preview);
    }

    @PostMapping("/{id}/confirm")
    Result confirm(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id, HttpSession session) {
        UUID actor = identities.resolve(user);
        shopping.checkWrite(house, actor);
        if (!(session.getAttribute(SESSION_KEY) instanceof Pending pending) || !pending.preview.id().equals(id)
                || !pending.house.equals(house) || !pending.actor.equals(actor) || Instant.now().isAfter(pending.expires)) {
            throw ShoppingProblem.invalid("A prévia expirou. Selecione o arquivo novamente.");
        }
        synchronized (pending) {
            if (pending.result == null) {
                pending.result = transaction.execute(status -> {
                    for (var row : pending.preview.rows()) {
                        if (row.status().equals("VÁLIDA")) {
                            var item = shopping.create(user, house, row.item());
                            if (row.purchaseStatus().equals("PURCHASED")) {
                                shopping.update(user, house, item.id(), ShoppingService.etag(item),
                                        JsonNodeFactory.instance.objectNode().put("status", "PURCHASED"));
                            }
                        }
                    }
                    return new Result(pending.preview.valid(), pending.preview.rejected(), pending.preview.ignored());
                });
            }
            return pending.result;
        }
    }

    private static String header(String value) {
        return switch (CsvRows.normalize(value)) {
            case "item" -> "nome";
            case "recorrente", "recorrente?" -> "tipo de compra";
            case "valor estimado (r$)" -> "valor estimado";
            case "observacoes" -> "observacao";
            default -> CsvRows.normalize(value);
        };
    }

    private static PreviewRow validate(List<String> headers, CsvRows.Row row, Integer defaultDays) {
        if (headers.size() != row.cells().size()) return invalid(row, "linha", "Número de campos diferente do cabeçalho.");
        var cells = FIELDS.stream().map(field -> {
            int index = headers.indexOf(field);
            return index < 0 ? "" : row.cells().get(index);
        }).toList();
        String[] texts = {"name", "unit", "category", "notes"};
        int[] positions = {0, 2, 3, 8};
        var draft = JsonNodeFactory.instance.objectNode();
        for (int index = 0; index < texts.length; index++) {
            int position = positions[index];
            String value = cells.get(position);
            if (position == 0 && value.isBlank() || value.indexOf(0) >= 0) {
                return invalid(row, FIELDS.get(position), "Informe um texto válido.");
            }
            if (!value.isBlank()) draft.put(texts[index], value);
        }
        if (!cells.get(1).isBlank()) {
            try {
                BigDecimal quantity = decimal(cells.get(1)).stripTrailingZeros();
                if (quantity.signum() <= 0 || quantity.precision() > 30 || quantity.scale() > 20) throw new ArithmeticException();
                draft.put("quantity", quantity);
            } catch (ArithmeticException failure) {
                return invalid(row, "quantidade", "Informe um número maior que zero.");
            }
        }
        String priority = switch (CsvRows.normalize(cells.get(4))) {
            case "baixa", "low" -> "LOW";
            case "media", "medium" -> "MEDIUM";
            case "alta", "high" -> "HIGH";
            case "" -> "";
            default -> null;
        };
        if (priority == null) return invalid(row, "prioridade", "Use baixa, média ou alta.");
        if (!priority.isEmpty()) draft.put("priority", priority);

        Boolean recurring = switch (CsvRows.normalize(cells.get(5))) {
            case "recorrente", "sim" -> true;
            case "", "esporadica", "esporadico", "nao" -> false;
            default -> null;
        };
        if (recurring == null) return invalid(row, "tipo de compra", "Use esporádica ou recorrente.");
        draft.put("recurring", recurring);
        String days = cells.get(6);
        if (recurring && days.isBlank() && defaultDays != null) {
            draft.put("replenishmentDays", defaultDays);
        } else if (recurring) {
            try {
                if (!days.matches("[0-9]+")) throw new NumberFormatException();
                int value = Integer.parseInt(days);
                if (value <= 0) throw new NumberFormatException();
                draft.put("replenishmentDays", value);
            } catch (NumberFormatException failure) {
                return invalid(row, "prazo de reposição", "Informe um prazo inteiro e positivo em dias.");
            }
        } else if (!days.isBlank()) {
            return invalid(row, "prazo de reposição", "Preencha o prazo apenas para compras recorrentes.");
        }
        if (!cells.get(7).isBlank()) {
            try {
                long minor = decimal(cells.get(7).replaceFirst("^R\\$\\s*", "")).movePointRight(2).longValueExact();
                draft.put("estimatedAmountMinor", minor);
            } catch (ArithmeticException failure) {
                return invalid(row, "valor estimado", "Informe um valor com até duas casas decimais.");
            }
        }
        String status = switch (CsvRows.normalize(cells.get(9))) {
            case "", "a comprar", "to_buy" -> "TO_BUY";
            case "comprado", "comprada", "purchased" -> "PURCHASED";
            default -> null;
        };
        if (status == null) return invalid(row, "status de compra", "Use a comprar ou comprado.");
        return new PreviewRow(row.line(), "VÁLIDA", null, null, ShoppingInput.parse(draft), status);
    }

    private static BigDecimal decimal(String value) {
        if (value.matches("[0-9]{1,3}(?:\\.[0-9]{3})+,[0-9]+")) value = value.replace(".", "");
        if (!value.matches("[0-9]+(?:[.,][0-9]+)?")) throw new ArithmeticException();
        return new BigDecimal(value.replace(',', '.'));
    }

    private static PreviewRow invalid(CsvRows.Row row, String field, String message) {
        return new PreviewRow(row.line(), "INVÁLIDA", field, message, null, null);
    }

    @ExceptionHandler(ShoppingProblem.class)
    ResponseEntity<ProblemDetail> problem(ShoppingProblem failure) {
        return ResponseEntity.status(failure.status).body(ProblemDetail.forStatusAndDetail(failure.status, failure.getMessage()));
    }

    record ImportedItem(ShoppingInput item, String status) {}
    record PreviewRow(int line, String status, String field, String reason, ShoppingInput item, String purchaseStatus) {}
    record Preview(UUID id, List<PreviewRow> rows, int valid, int rejected, int ignored) {}
    record Result(int imported, int rejected, int ignored) {}

    private static final class Pending {
        final Preview preview;
        final UUID house;
        final UUID actor;
        final Instant expires = Instant.now().plusSeconds(900);
        Result result;

        Pending(Preview preview, UUID house, UUID actor) {
            this.preview = preview;
            this.house = house;
            this.actor = actor;
        }
    }
}
