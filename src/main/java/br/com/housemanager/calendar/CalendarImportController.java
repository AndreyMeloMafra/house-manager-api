package br.com.housemanager.calendar;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/calendar/imports/previews")
class CalendarImportController {
    private static final String PREVIEW = CalendarImportController.class.getName() + ".preview";
    private final CalendarImportService service;
    private final CalendarConnections connections;
    private final CalendarProviderClient provider;

    CalendarImportController(CalendarImportService service, CalendarConnections connections, CalendarProviderClient provider) {
        this.service = service;
        this.connections = connections;
        this.provider = provider;
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    CalendarImportService.Preview preview(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam String weekStart, @RequestParam MultipartFile file, HttpSession session) {
        if (file.isEmpty() || file.getSize() > IcalendarFile.MAX_BYTES) {
            throw CalendarProblem.invalid("Envie um arquivo .ics de até 512 KB.");
        }
        try {
            var stored = service.preview(user, houseId, weekStart, file.getBytes());
            session.setAttribute(PREVIEW, stored);
            return stored.preview();
        } catch (IOException failure) {
            throw CalendarProblem.invalid("Não foi possível ler o arquivo iCalendar.");
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    CalendarImportService.Preview connected(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body, HttpSession session) {
        if (!body.isObject() || body.size() != 3 || !body.path("connectionId").isTextual()
                || !body.path("calendarId").isTextual() || !body.path("weekStart").isTextual()
                || body.path("calendarId").asText().isBlank()) {
            throw CalendarProblem.invalid("Selecione o calendário externo e a semana.");
        }
        UUID connectionId;
        try {
            String value = body.path("connectionId").asText();
            connectionId = UUID.fromString(value);
            if (!connectionId.toString().equalsIgnoreCase(value)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException failure) {
            throw CalendarProblem.invalid("Selecione uma conexão de calendário válida.");
        }
        var stored = service.connected(user, houseId, connectionId, body.path("calendarId").asText(),
                body.path("weekStart").asText(), session, connections, provider);
        session.setAttribute(PREVIEW, stored);
        return stored.preview();
    }

    @PostMapping("/{previewId}/confirm")
    CalendarImportService.Result confirm(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID previewId, @RequestBody JsonNode body, HttpSession session) {
        var preview = (CalendarImportService.StoredPreview) session.getAttribute(PREVIEW);
        return service.confirm(user, houseId, previewId, preview, body);
    }
}
