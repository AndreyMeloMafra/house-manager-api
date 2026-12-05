package br.com.housemanager.finance;

import br.com.housemanager.files.SafeUpload;
import br.com.housemanager.session.UserIdentityRepository;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/houses/{house}/finance/expenses/{expense}/receipts")
class FinanceReceipts {
    private final JdbcClient jdbc;
    private final FinanceService finance;
    private final UserIdentityRepository identities;

    FinanceReceipts(JdbcClient jdbc, FinanceService finance, UserIdentityRepository identities) {
        this.jdbc = jdbc;
        this.finance = finance;
        this.identities = identities;
    }

    @GetMapping
    ResponseEntity<List<Receipt>> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID expense) {
        authorize(user, house, expense, false);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(jdbc.sql("""
                SELECT id, mime FROM finance_receipt WHERE house_id=:house AND expense_id=:expense ORDER BY id
                """).param("house", house).param("expense", expense).query(Receipt.class).list());
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Receipt> upload(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID expense,
            @RequestParam MultipartFile file) {
        authorize(user, house, expense, true);
        var upload = SafeUpload.read(file, true);
        var id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO finance_receipt(id, house_id, expense_id, mime, content)
                VALUES(:id,:house,:expense,:mime,:content)
                """).param("id", id).param("house", house).param("expense", expense)
                .param("mime", upload.mime()).param("content", upload.bytes()).update();
        return ResponseEntity.status(201).body(new Receipt(id, upload.mime()));
    }

    @GetMapping("/{id}")
    ResponseEntity<byte[]> download(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID expense,
            @PathVariable UUID id) {
        authorize(user, house, expense, false);
        var file = jdbc.sql("SELECT mime, content AS bytes FROM finance_receipt WHERE house_id=:house AND expense_id=:expense AND id=:id")
                .param("house", house).param("expense", expense).param("id", id).query(SafeUpload.class).optional()
                .orElseThrow(FinanceProblem::unavailable);
        String suffix = switch (file.mime()) {
            case "application/pdf" -> ".pdf";
            case "image/png" -> ".png";
            default -> ".jpg";
        };
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(MediaType.parseMediaType(file.mime()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("comprovante" + suffix).build().toString())
                .body(file.bytes());
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> remove(@AuthenticationPrincipal OidcUser user, @PathVariable UUID house, @PathVariable UUID expense,
            @PathVariable UUID id) {
        authorize(user, house, expense, true);
        if (jdbc.sql("DELETE FROM finance_receipt WHERE house_id=:house AND expense_id=:expense AND id=:id")
                .param("house", house).param("expense", expense).param("id", id).update() == 0) throw FinanceProblem.unavailable();
        return ResponseEntity.noContent().build();
    }

    private void authorize(OidcUser user, UUID house, UUID expense, boolean write) {
        finance.find(house, expense, LocalDate.now(finance.authorize(house, identities.resolve(user), write)));
    }

    @ExceptionHandler(FinanceProblem.class)
    ResponseEntity<org.springframework.http.ProblemDetail> problem(FinanceProblem failure) {
        return ResponseEntity.status(failure.status).body(org.springframework.http.ProblemDetail.forStatusAndDetail(failure.status, failure.getMessage()));
    }

    record Receipt(UUID id, String mime) {}
}
