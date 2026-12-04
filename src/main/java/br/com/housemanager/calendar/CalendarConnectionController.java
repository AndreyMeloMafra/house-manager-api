package br.com.housemanager.calendar;

import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
class CalendarConnectionController {
    private static final String BASE = "/api/v1/houses/{houseId}/calendar/connections";
    private final CalendarConnections connections;

    CalendarConnectionController(CalendarConnections connections) {
        this.connections = connections;
    }

    @GetMapping(BASE)
    List<CalendarConnections.ConnectionView> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId, HttpSession session) {
        return connections.list(user, houseId, session);
    }

    @PostMapping(BASE)
    CalendarConnections.Authorization start(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body, HttpSession session) {
        if (!body.isObject() || body.size() != 1 || !body.path("provider").isTextual()) {
            throw CalendarProblem.invalid("Informe a origem do calendário.");
        }
        return connections.start(user, houseId, CalendarProviderClient.Provider.parse(body.path("provider").asText()), session);
    }

    @DeleteMapping(BASE + "/{connectionId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disconnect(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId, @PathVariable UUID connectionId,
            HttpSession session) {
        connections.disconnect(user, houseId, connectionId, session);
    }

    @GetMapping(BASE + "/{connectionId}/calendars")
    List<CalendarProviderClient.NamedCalendar> calendars(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID connectionId, HttpSession session) {
        return connections.calendars(user, houseId, connectionId, session);
    }

    @GetMapping("/api/v1/calendar/connections/callback/{provider}")
    ResponseEntity<Void> callback(@AuthenticationPrincipal OidcUser user, @PathVariable String provider,
            @RequestParam String state, @RequestParam(required = false) String code, HttpSession session) {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
                .location(connections.callback(user, CalendarProviderClient.Provider.parse(provider), state, code, session)).build();
    }
}
