package br.com.housemanager.maintenance;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import br.com.housemanager.files.SafeUpload;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{house}/maintenance-cases/{id}")
class MaintenanceDetailsController {
    private final MaintenanceService maintenance;
    private final JdbcClient jdbc;

    MaintenanceDetailsController(MaintenanceService maintenance, JdbcClient jdbc) {
        this.maintenance = maintenance;
        this.jdbc = jdbc;
    }

    @GetMapping("/history")
    List<StatusChange> history(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id) {
        maintenance.verifyCase(user, house, id, false);
        return jdbc.sql("""
                SELECT previous_status, status, reason, occurred_at FROM maintenance_status_change
                WHERE case_id = :id ORDER BY occurred_at, id
                """).param("id", id).query(StatusChange.class).list();
    }

    @GetMapping("/quotes")
    List<JsonNode> quotes(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id) {
        maintenance.verifyCase(user, house, id, false);
        return jdbc.sql("""
                SELECT jsonb_build_object('id', id, 'provider', provider, 'phone', phone, 'totalMinor',
                    COALESCE((SELECT SUM((item ->> 'amountMinor')::numeric) FROM jsonb_array_elements(items) AS entry(item)), total_minor),
                    'items', items)::text
                FROM maintenance_quote WHERE case_id = :id ORDER BY provider, id
                """).param("id", id).query(String.class).list().stream().map(JSON::readTree).toList();
    }

    @PostMapping("/quotes")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, UUID> saveQuote(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house,
            @PathVariable UUID id, @RequestBody JsonNode body) {
        UUID quote = UUID.randomUUID();
        persistQuote(user, house, id, quote, body, false);
        return Map.of("id", quote);
    }

    @PutMapping("/quotes/{quote}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void updateQuote(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house,
            @PathVariable UUID id, @PathVariable UUID quote, @RequestBody JsonNode body) {
        persistQuote(user, house, id, quote, body, true);
    }

    private void persistQuote(OidcUser user, UUID house, UUID id, UUID quote, JsonNode body, boolean editing) {
        maintenance.verifyCase(user, house, id, true);
        String provider = text(body.path("provider"));
        String phone = text(body.path("phone"));
        JsonNode items = body.path("items");
        if (items.isMissingNode()) items = JSON.createArrayNode();
        if (!items.isArray() || items.size() > 100) throw invalidQuote();
        long total = items.isEmpty() ? money(body.path("totalMinor")) : 0;
        for (var item : items) {
            if (!item.isObject() || item.size() != 2) throw invalidQuote();
            text(item.path("name"));
            long amount = money(item.path("amountMinor"));
            if (amount > Long.MAX_VALUE - total) throw invalidQuote();
            total += amount;
        }
        int changed = jdbc.sql(editing ? """
                UPDATE maintenance_quote SET provider = :provider, phone = :phone, total_minor = :total, items = CAST(:items AS jsonb)
                WHERE case_id = :case AND id = :id
                """ : """
                INSERT INTO maintenance_quote (id, case_id, provider, phone, total_minor, items)
                VALUES (:id, :case, :provider, :phone, :total, CAST(:items AS jsonb))
                """).param("id", quote).param("case", id).param("provider", provider).param("phone", phone)
                .param("total", total).param("items", items.toString()).update();
        if (changed == 0) throw MaintenanceProblem.unavailable();
        maintenance.announce(house, id);
    }

    @DeleteMapping("/quotes/{quote}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void deleteQuote(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id, @PathVariable UUID quote) {
        maintenance.verifyCase(user, house, id, true);
        int deleted = jdbc.sql("DELETE FROM maintenance_quote WHERE case_id = :case AND id = :id")
                .param("case", id).param("id", quote).update();
        if (deleted == 0) throw MaintenanceProblem.unavailable();
        maintenance.announce(house, id);
    }

    @GetMapping("/images")
    List<UUID> images(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id) {
        maintenance.verifyCase(user, house, id, false);
        return jdbc.sql("SELECT id FROM maintenance_image WHERE case_id = :id ORDER BY id").param("id", id).query(UUID.class).list();
    }

    @GetMapping("/images/{image}")
    ResponseEntity<byte[]> image(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id, @PathVariable UUID image) {
        maintenance.verifyCase(user, house, id, false);
        var file = jdbc.sql("SELECT mime, content FROM maintenance_image WHERE case_id = :case AND id = :id")
                .param("case", id).param("id", image).query(SavedImage.class).optional().orElseThrow(MaintenanceProblem::unavailable);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(file.mime())).body(file.content());
    }

    @PostMapping(path = "/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Map<String, UUID> upload(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house,
            @PathVariable UUID id, @RequestParam MultipartFile file) {
        maintenance.verifyCase(user, house, id, true);
        long count = jdbc.sql("SELECT count(*) FROM maintenance_image WHERE case_id = :id").param("id", id).query(Long.class).single();
        if (count >= 10) throw MaintenanceProblem.invalid("Cada manutenção aceita até 10 imagens.");
        var upload = SafeUpload.read(file, false);
        UUID image = UUID.randomUUID();
        jdbc.sql("INSERT INTO maintenance_image (id, case_id, mime, content) VALUES (:id, :case, :mime, :content)")
                .param("id", image).param("case", id).param("mime", upload.mime()).param("content", upload.bytes()).update();
        maintenance.announce(house, id);
        return Map.of("id", image);
    }

    @DeleteMapping("/images/{image}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void deleteImage(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID id, @PathVariable UUID image) {
        maintenance.verifyCase(user, house, id, true);
        int deleted = jdbc.sql("DELETE FROM maintenance_image WHERE case_id = :case AND id = :id")
                .param("case", id).param("id", image).update();
        if (deleted == 0) throw MaintenanceProblem.unavailable();
        maintenance.announce(house, id);
    }

    @ExceptionHandler(MaintenanceProblem.class)
    ResponseEntity<org.springframework.http.ProblemDetail> error(MaintenanceProblem problem) {
        var detail = org.springframework.http.ProblemDetail.forStatusAndDetail(problem.status, problem.getMessage());
        detail.setProperty("code", problem.code);
        return ResponseEntity.status(problem.status).body(detail);
    }

    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    private static String text(JsonNode value) {
        if (!value.isTextual()) throw invalidQuote();
        String text = value.asText().strip();
        if (text.isEmpty() || text.length() > 200 || text.indexOf(0) >= 0) throw invalidQuote();
        return text;
    }

    private static long money(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) throw invalidQuote();
        return value.asLong();
    }

    private static MaintenanceProblem invalidQuote() {
        return MaintenanceProblem.invalid("Informe prestador, telefone e valores válidos para o orçamento.");
    }

    record StatusChange(String previousStatus, String status, String reason, OffsetDateTime occurredAt) {}
    record SavedImage(String mime, byte[] content) {}
}
