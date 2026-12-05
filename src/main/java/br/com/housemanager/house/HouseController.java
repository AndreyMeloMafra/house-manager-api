package br.com.housemanager.house;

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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses")
class HouseController {
    private final HouseService houses;

    HouseController(HouseService houses) {
        this.houses = houses;
    }

    @GetMapping
    List<HouseService.House> list(@AuthenticationPrincipal OidcUser user) {
        return houses.list(user);
    }

    @GetMapping("/{houseId}")
    ResponseEntity<HouseService.House> get(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        HouseService.House house = houses.get(user, houseId);
        String role = houses.role(user, houseId);
        return ResponseEntity.ok().eTag(HouseService.etag(house))
                .header("X-House-Can-Register-Maintenance", Boolean.toString(!"VISITOR".equals(role)))
                .header("X-House-Can-Edit", Boolean.toString(HouseService.allowsEdit(role)))
                .header("X-House-Can-Access-Finance", Boolean.toString(HouseService.allowsEdit(role) && houses.financeEnabled(houseId)))
                .header("X-House-Can-Delete", Boolean.toString("CREATOR_RESIDENT".equals(role)))
                .body(house);
    }

    @DeleteMapping("/{houseId}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        houses.delete(user, houseId);
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/{houseId}")
    ResponseEntity<HouseService.House> update(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody JsonNode body) {
        HouseService.House house = houses.update(user, houseId, ifMatch, body);
        return ResponseEntity.ok().eTag(HouseService.etag(house)).body(house);
    }

    @PostMapping
    ResponseEntity<HouseService.House> create(@AuthenticationPrincipal OidcUser user, @RequestBody JsonNode body) {
        HouseService.House house = houses.create(user, HouseInput.from(body));
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Long.toString(house.version())).body(house);
    }

    @ExceptionHandler(HouseProblem.class)
    ResponseEntity<Problem> domainProblem(HouseProblem exception) {
        return problem(exception.status, exception.code, exception.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> malformedInput() {
        return domainProblem(HouseProblem.invalid("Envie um cadastro de casa válido em JSON."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> databaseFailure(DataAccessException failure) {
        org.slf4j.LoggerFactory.getLogger(HouseController.class).error("Falha de persistência em Casas ({})",
                failure.getClass().getSimpleName());
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "HOUSE_STORAGE_FAILURE",
                "Não foi possível concluir a operação com casas.");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
