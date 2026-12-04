package br.com.housemanager.meal;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/meal-plan")
class MealPlanController {
    private final MealPlanService service;

    MealPlanController(MealPlanService service) {
        this.service = service;
    }

    @GetMapping
    ResponseEntity<List<MealPlanService.Meal>> list(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @RequestParam String weekStart) {
        var week = service.list(user, houseId, weekStart);
        return ResponseEntity.ok().header("X-House-Time-Zone", week.timeZone()).body(week.items());
    }

    @PutMapping("/{date}/{mealType}")
    MealPlanService.Meal save(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId, @PathVariable String date,
            @PathVariable MealPlanService.MealType mealType, @RequestBody JsonNode body) {
        return service.save(user, houseId, date, mealType, body);
    }

    @ExceptionHandler(MealPlanService.Problem.class)
    ResponseEntity<ErrorBody> problem(MealPlanService.Problem failure) {
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new ErrorBody(failure.status.getReasonPhrase(), failure.status.value(), failure.code, failure.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    ResponseEntity<ErrorBody> invalid() {
        return problem(new MealPlanService.Problem(HttpStatus.BAD_REQUEST, "INVALID_MEAL_PLAN", "Confira os dados enviados para o cardápio."));
    }

    record ErrorBody(String title, int status, String code, String detail) {}
}
