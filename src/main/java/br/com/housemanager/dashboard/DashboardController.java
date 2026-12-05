package br.com.housemanager.dashboard;

import java.util.List;
import java.util.Map;

import br.com.housemanager.calendar.CalendarService;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import tools.jackson.databind.JsonNode;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/dashboard")
class DashboardController {
    private final DashboardService dashboard;
    private final CalendarService calendar;

    DashboardController(DashboardService dashboard, CalendarService calendar) {
        this.dashboard = dashboard;
        this.calendar = calendar;
    }

    @GetMapping("/activity")
    List<DashboardService.Activity> activity(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "9223372036854775807") long before) {
        return dashboard.activity(user, houseId, before);
    }

    @GetMapping("/today")
    CalendarService.Today today(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return calendar.today(user, houseId);
    }

    @GetMapping("/preferences")
    Map<String, List<String>> preferences(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return Map.of("cardOrder", dashboard.order(user, houseId));
    }

    @PutMapping("/preferences")
    Map<String, List<String>> preferences(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        return Map.of("cardOrder", dashboard.saveOrder(user, houseId, body));
    }

    @GetMapping
    Map<String, Object> read(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return dashboard.read(user, houseId);
    }
}
