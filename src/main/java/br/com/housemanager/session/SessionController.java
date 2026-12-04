package br.com.housemanager.session;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SessionController {
    private final UserIdentityRepository identities;

    SessionController(UserIdentityRepository identities) {
        this.identities = identities;
    }

    @GetMapping("/api/v1/session")
    SessionResponse session(@AuthenticationPrincipal OidcUser user, CsrfToken csrf) {
        UUID id = identities.findOrCreate(user.getIssuer().toString(), user.getSubject());
        String name = user.getFullName();
        return new SessionResponse(id, name == null || name.isBlank() ? "Usuário" : name, csrf.getToken());
    }

    @PostMapping("/api/v1/session/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        new SecurityContextLogoutHandler().logout(request, response, authentication);
    }

    record SessionResponse(UUID userId, String displayName, String csrfToken) {}
}
