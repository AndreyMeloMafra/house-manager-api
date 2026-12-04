package br.com.housemanager.calendar;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/calendar/events")
class CalendarController {
    private final CalendarService service;

    CalendarController(CalendarService service) {
        this.service = service;
    }

    @GetMapping
    ResponseEntity<List<CalendarService.Event>> list(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @RequestParam String weekStart) {
        var week = service.list(user, houseId, weekStart);
        return ResponseEntity.ok().header("X-House-Time-Zone", week.timeZone()).body(week.events());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CalendarService.Event create(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        return service.create(user, houseId, body);
    }

    @PatchMapping("/{eventId}")
    CalendarService.Event update(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID eventId, @RequestBody JsonNode body) {
        return service.update(user, houseId, eventId, body);
    }

    @DeleteMapping("/{eventId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId, @PathVariable UUID eventId) {
        service.delete(user, houseId, eventId);
    }

}

@RestControllerAdvice(assignableTypes = {CalendarController.class, CalendarImportController.class, CalendarConnectionController.class})
class CalendarErrors {
    @ExceptionHandler(CalendarProblem.class)
    ResponseEntity<Problem> problem(CalendarProblem failure) {
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(failure.status.getReasonPhrase(), failure.status.value(), failure.code, failure.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MultipartException.class})
    ResponseEntity<Problem> invalid() {
        return problem(CalendarProblem.invalid("Confira os dados enviados para a agenda."));
    }

    record Problem(String title, int status, String code, String detail) {}
}
