package br.com.housemanager.finance;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/finance")
class FinanceController {
    private final FinanceService finance;

    private final FinanceSummaryService summaries;

    private final FinancePlanning planning;

    FinanceController(FinanceService finance, FinanceSummaryService summaries, FinancePlanning planning) {
        this.planning = planning;
        this.finance = finance;
        this.summaries = summaries;
    }

    @PostMapping("/planning/installments")
    List<FinanceService.Expense> installments(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        return planning.installments(user, houseId, body);
    }

    @DeleteMapping("/planning/installments/{groupId}/pending")
    Map<String, Integer> cancelPending(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID groupId) {
        return Map.of("removed", planning.cancelPending(user, houseId, groupId));
    }

    @GetMapping("/planning/series")
    List<FinancePlanning.Series> series(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return planning.series(user, houseId);
    }

    @PostMapping("/planning/series")
    ResponseEntity<Map<String, UUID>> createSeries(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", planning.createSeries(user, houseId, body)));
    }

    @PostMapping("/planning/series/{seriesId}/generate")
    Map<String, Integer> generate(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID seriesId, @RequestParam LocalDate until) {
        return Map.of("created", planning.generate(user, houseId, seriesId, until));
    }

    @PutMapping("/planning/budget/{month}")
    ResponseEntity<Void> setBudget(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable String month, @RequestBody JsonNode body) {
        planning.setBudget(user, houseId, month, body);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/planning/evolution")
    List<FinancePlanning.MonthReport> evolution(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam String from, @RequestParam String to, @RequestParam(required = false) String category,
            @RequestParam(required = false) String kind) {
        return planning.evolution(user, houseId, from, to, category, kind);
    }

    @GetMapping("/expenses")
    ResponseEntity<List<FinanceService.Expense>> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam(required = false) String month) {
        var result = finance.list(user, houseId, month);
        return ResponseEntity.ok().header("X-House-Time-Zone", result.timeZone()).body(result.items());
    }

    @PostMapping("/expenses")
    ResponseEntity<FinanceService.Expense> create(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(finance.create(user, houseId, body));
    }

    @PatchMapping("/expenses/{expenseId}")
    FinanceService.Expense update(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID expenseId, @RequestBody JsonNode body) {
        return finance.update(user, houseId, expenseId, body);
    }

    @PutMapping("/expenses/{expenseId}/payment")
    FinanceService.Expense pay(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID expenseId, @RequestBody JsonNode body) {
        return finance.recordPayment(user, houseId, expenseId, body);
    }

    @DeleteMapping("/expenses/{expenseId}/payment")
    FinanceService.Expense undoPayment(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID expenseId) {
        return finance.undoPayment(user, houseId, expenseId);
    }

    @PutMapping("/incomes/{month}/{userId}")
    ResponseEntity<Void> income(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable String month, @PathVariable UUID userId, @RequestBody JsonNode body) {
        finance.upsertOwnIncome(user, houseId, month, userId, body);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/summary")
    FinanceSummaryService.Summary summary(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam String month) {
        return summaries.read(user, houseId, month);
    }

    @ExceptionHandler(FinanceProblem.class)
    ResponseEntity<Problem> domain(FinanceProblem problem) {
        return response(problem.status, problem.code, problem.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Problem> invalid() {
        return domain(FinanceProblem.invalid("Confira os dados enviados."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> storage() {
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "FINANCE_STORAGE_FAILURE",
                "Não foi possível salvar ou consultar a despesa.");
    }

    private static ResponseEntity<Problem> response(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
