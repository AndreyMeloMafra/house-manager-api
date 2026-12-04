package br.com.housemanager.member;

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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1")
class InvitationController {
    private final InvitationService invitations;

    InvitationController(InvitationService invitations) {
        this.invitations = invitations;
    }

    @PostMapping("/houses/{houseId}/invitations")
    ResponseEntity<InvitationService.Invite> create(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(invitations.create(user, houseId, body));
    }

    @GetMapping("/houses/{houseId}/invitations")
    List<InvitationService.SentInvite> sent(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return invitations.sent(user, houseId);
    }

    @PostMapping("/houses/{houseId}/invitations/{id}/resend")
    ResponseEntity<InvitationService.Invite> resend(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(invitations.resend(user, houseId, id));
    }

    @GetMapping("/invitations/{id}")
    InvitationService.Preview preview(@AuthenticationPrincipal OidcUser user, @PathVariable UUID id) {
        return invitations.preview(user, id);
    }

    @PostMapping("/invitations/{id}/accept")
    InvitationService.Member accept(@AuthenticationPrincipal OidcUser user, @PathVariable UUID id) {
        return invitations.accept(user, id);
    }

    @PostMapping("/invitations/{id}/decline")
    ResponseEntity<Void> decline(@AuthenticationPrincipal OidcUser user, @PathVariable UUID id) {
        invitations.decline(user, id);
        return ResponseEntity.noContent().build();
    }

    @PatchMapping("/houses/{houseId}/members/{userId}/role")
    InvitationService.Member changeRole(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID userId, @RequestBody JsonNode body) {
        return invitations.changeRole(user, houseId, userId, body);
    }

    @DeleteMapping("/houses/{houseId}/members/me")
    ResponseEntity<Void> leaveHouse(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        invitations.leaveHouse(user, houseId);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/houses/{houseId}/members/{userId}")
    ResponseEntity<Void> removeMember(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID userId) {
        invitations.removeMember(user, houseId, userId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/houses/{houseId}/members")
    List<InvitationService.Member> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId) {
        return invitations.list(user, houseId);
    }

    @ExceptionHandler(InvitationProblem.class)
    ResponseEntity<Problem> domain(InvitationProblem failure) {
        return problem(failure.status, failure.code, failure.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Problem> malformed() {
        return domain(InvitationProblem.invalid("Envie um convite válido em JSON."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> databaseFailure() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INVITATION_STORAGE_FAILURE",
                "Não foi possível concluir a operação com o convite.");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
