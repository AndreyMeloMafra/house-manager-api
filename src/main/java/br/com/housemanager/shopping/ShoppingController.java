package br.com.housemanager.shopping;

import java.util.List;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/shopping-items")
class ShoppingController {
    private final ShoppingService shopping;

    ShoppingController(ShoppingService shopping) {
        this.shopping = shopping;
    }

    @GetMapping
    ResponseEntity<List<ShoppingService.Item>> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam(required = false) String status, @RequestParam(required = false) Boolean recurring) {
        var result = shopping.list(user, houseId, status, recurring);
        return ResponseEntity.ok().header("X-House-Time-Zone", result.timeZone()).body(result.items());
    }

    @PostMapping
    ResponseEntity<ShoppingService.Item> create(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @RequestBody JsonNode body) {
        var item = shopping.create(user, houseId, ShoppingInput.parse(body));
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Long.toString(item.version())).body(item);
    }

    @GetMapping("/{itemId}")
    ResponseEntity<ShoppingService.Item> item(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID itemId) {
        var item = shopping.get(user, houseId, itemId);
        return ResponseEntity.ok().eTag(ShoppingService.etag(item)).body(item);
    }

    @PatchMapping("/{itemId}")
    ResponseEntity<ShoppingService.Item> update(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID itemId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody JsonNode body) {
        var item = shopping.update(user, houseId, itemId, ifMatch, body);
        return ResponseEntity.ok().eTag(ShoppingService.etag(item)).body(item);
    }

    @DeleteMapping("/{itemId}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID itemId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        shopping.delete(user, houseId, itemId, ifMatch);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ShoppingProblem.class)
    ResponseEntity<Problem> domain(ShoppingProblem failure) {
        return problem(failure.status, failure.code, failure.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Problem> invalid() {
        return domain(ShoppingProblem.invalid("Confira os campos e filtros enviados."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> storageFailure() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "SHOPPING_STORAGE_FAILURE",
                "Não foi possível salvar ou consultar os itens.");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
