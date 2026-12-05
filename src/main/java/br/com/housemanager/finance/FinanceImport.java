package br.com.housemanager.finance;

import br.com.housemanager.files.CsvRows;
import br.com.housemanager.session.UserIdentityRepository;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@RestController
@RequestMapping("/api/v1/houses/{house}/finance/imports")
class FinanceImport {
    private static final String PREVIEW = FinanceImport.class.getName();
    private static final List<String> HEADERS = List.of("descricao", "tipo", "categoria", "valor", "vencimento", "compartilhada", "responsavel");
    private static final DateTimeFormatter BR_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu").withResolverStyle(ResolverStyle.STRICT);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final FinanceService finance;
    private final UserIdentityRepository identities;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    FinanceImport(FinanceService finance, UserIdentityRepository identities, JdbcClient jdbc, TransactionTemplate transaction) {
        this.finance = finance;
        this.identities = identities;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    @PostMapping
    ResponseEntity<Preview> preview(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house,
            @RequestParam MultipartFile file, HttpSession session) {
        UUID actor = identities.resolve(user);
        finance.authorize(house, actor, true);
        List<CsvRows.Row> rows;
        try {
            rows = CsvRows.read(file);
        } catch (IllegalArgumentException failure) {
            throw FinanceProblem.invalid(failure.getMessage());
        }
        var headers = rows.isEmpty() ? List.<String>of() : rows.getFirst().cells().stream().map(CsvRows::normalize).toList();
        if (HEADERS.stream().anyMatch(field -> java.util.Collections.frequency(headers, field) != 1)) {
            throw FinanceProblem.invalid("Inclua uma única coluna para cada campo obrigatório: descrição, tipo, categoria, valor, vencimento, compartilhada e responsável.");
        }
        var members = members(house);
        var seen = new HashSet<ExpenseInput>();
        var valid = new ArrayList<ObjectNode>();
        var results = new ArrayList<PreviewRow>();
        for (var row : rows.subList(1, rows.size())) {
            var result = validate(headers, row, members);
            if (result.draft() != null && !seen.add(ExpenseInput.parse(result.draft(), null))) {
                result = new PreviewRow(row.line(), "IGNORADA", "linha", "Despesa repetida no arquivo.", result.draft());
            }
            results.add(result);
            if (result.status().equals("VÁLIDA")) valid.add(result.draft());
        }
        int ignored = (int) results.stream().filter(row -> row.status().equals("IGNORADA")).count();
        var preview = new Preview(UUID.randomUUID(), results, valid.size(), results.size() - valid.size() - ignored, ignored);
        session.setAttribute(PREVIEW, new Pending(preview, house, actor, Instant.now().plusSeconds(900), List.copyOf(valid)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(preview);
    }

    @PostMapping("/{id}/confirm")
    ResponseEntity<Result> confirm(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id,
            HttpSession session) {
        UUID actor = identities.resolve(user);
        finance.authorize(house, actor, true);
        if (!(session.getAttribute(PREVIEW) instanceof Pending pending) || !pending.preview.id().equals(id)
                || !pending.house.equals(house) || !pending.actor.equals(actor) || Instant.now().isAfter(pending.expires)) {
            throw FinanceProblem.invalid("A prévia expirou. Selecione o arquivo novamente.");
        }
        synchronized (pending) {
            if (pending.result == null) {
                pending.result = transaction.execute(status -> {
                    for (var draft : pending.drafts) finance.create(user, house, draft);
                    return new Result(pending.drafts.size(), pending.preview.rejected(), pending.preview.ignored());
                });
            }
            return ResponseEntity.ok(pending.result);
        }
    }

    private List<Member> members(UUID house) {
        return jdbc.sql("""
                SELECT m.user_id AS id, u.display_name AS name FROM house_membership m JOIN app_user u ON u.id=m.user_id
                WHERE m.house_id=:house AND m.role IN ('RESIDENT','CREATOR_RESIDENT')
                """).param("house", house).query(Member.class).list();
    }

    private static PreviewRow validate(List<String> headers, CsvRows.Row row, List<Member> members) {
        if (row.cells().size() != headers.size()) return invalid(row, "linha", "Número de campos diferente do cabeçalho.");
        var cells = HEADERS.stream().map(key -> row.cells().get(headers.indexOf(key))).toList();
        if (cells.get(0).isBlank() || cells.get(0).indexOf(0) >= 0) return invalid(row, "descrição", "Informe uma descrição válida.");
        String kind = switch (CsvRows.normalize(cells.get(1))) {
            case "fixa", "fixo", "fixed" -> "FIXED";
            case "variavel", "variable" -> "VARIABLE";
            default -> null;
        };
        if (kind == null) return invalid(row, "tipo", "Use fixa ou variável.");
        if (cells.get(2).isBlank() || cells.get(2).indexOf(0) >= 0) return invalid(row, "categoria", "Informe uma categoria válida.");
        long amount;
        try {
            String value = cells.get(3).replaceFirst("^R\\$\\s*", "");
            if (value.contains(",")) value = value.replace(".", "").replace(',', '.');
            if (!value.matches("[0-9]+(?:\\.[0-9]{1,2})?")) throw new ArithmeticException();
            amount = new BigDecimal(value).movePointRight(2).longValueExact();
            if (amount <= 0) throw new ArithmeticException();
        } catch (ArithmeticException failure) {
            return invalid(row, "valor", "Informe um valor positivo, como 125,90.");
        }
        Boolean shared = switch (CsvRows.normalize(cells.get(5))) {
            case "sim", "true", "1", "compartilhada" -> true;
            case "nao", "false", "0", "individual" -> false;
            default -> null;
        };
        if (shared == null) return invalid(row, "compartilhada", "Use sim ou não.");
        String name = CsvRows.normalize(cells.get(6));
        var responsible = members.stream().filter(member -> member.id().toString().equals(name)
                || (member.name() != null && CsvRows.normalize(member.name()).equals(name))).toList();
        if (responsible.isEmpty() && !name.isBlank() && !name.contains(" ")) {
            responsible = members.stream().filter(member -> member.name() != null
                    && CsvRows.normalize(member.name()).split("\\s+", 2)[0].equals(name)).toList();
        }
        if (responsible.size() != 1) return invalid(row, "responsável", "Informe um nome que identifique um único morador ativo ou use seu ID.");
        ObjectNode draft = JSON.createObjectNode().put("description", cells.get(0)).put("category", cells.get(2))
                .put("kind", kind).put("amountMinor", amount).put("shared", shared).put("responsibleId", responsible.getFirst().id().toString());
        if (!cells.get(4).isBlank()) {
            try {
                LocalDate due = cells.get(4).contains("/") ? LocalDate.parse(cells.get(4), BR_DATE) : LocalDate.parse(cells.get(4));
                if (due.getYear() < 1 || due.getYear() > 9999) throw new java.time.DateTimeException("Ano inválido");
                draft.put("dueOn", due.toString());
            } catch (java.time.DateTimeException failure) {
                return invalid(row, "vencimento", "Use DD/MM/AAAA ou AAAA-MM-DD.");
            }
        }
        ExpenseInput.parse(draft, null);
        return new PreviewRow(row.line(), "VÁLIDA", null, null, draft);
    }

    private static PreviewRow invalid(CsvRows.Row row, String field, String message) {
        return new PreviewRow(row.line(), "INVÁLIDA", field, message, null);
    }

    @ExceptionHandler(FinanceProblem.class)
    ResponseEntity<org.springframework.http.ProblemDetail> problem(FinanceProblem failure) {
        return ResponseEntity.status(failure.status).body(org.springframework.http.ProblemDetail.forStatusAndDetail(failure.status, failure.getMessage()));
    }

    record Member(UUID id, String name) {}
    record PreviewRow(int line, String status, String field, String reason, ObjectNode draft) {}
    record Preview(UUID id, List<PreviewRow> rows, int valid, int rejected, int ignored) {}
    record Result(int imported, int rejected, int ignored) {}

    private static final class Pending {
        final Preview preview;
        final UUID house;
        final UUID actor;
        final Instant expires;
        final List<ObjectNode> drafts;
        Result result;

        Pending(Preview preview, UUID house, UUID actor, Instant expires, List<ObjectNode> drafts) {
            this.preview = preview;
            this.house = house;
            this.actor = actor;
            this.expires = expires;
            this.drafts = drafts;
        }
    }
}
