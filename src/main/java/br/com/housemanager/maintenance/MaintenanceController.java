package br.com.housemanager.maintenance;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/maintenance-cases")
class MaintenanceController {
    private final MaintenanceService service;

    MaintenanceController(MaintenanceService service) {
        this.service = service;
    }

    @GetMapping
    List<MaintenanceService.Occurrence> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return service.list(user, houseId);
    }

    @PostMapping
    ResponseEntity<MaintenanceService.Occurrence> create(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(service.create(user, houseId, body));
    }

    @PatchMapping("/{caseId}")
    MaintenanceService.Occurrence update(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID caseId, @RequestBody JsonNode body) {
        return service.update(user, houseId, caseId, body);
    }

    @ExceptionHandler(MaintenanceProblem.class)
    ResponseEntity<Problem> domain(MaintenanceProblem failure) {
        return problem(failure.status, failure.code, failure.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Problem> invalid() {
        return domain(MaintenanceProblem.invalid("Confira os dados enviados."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> storage() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "MAINTENANCE_STORAGE_FAILURE",
                "Não foi possível salvar ou consultar as manutenções.");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
