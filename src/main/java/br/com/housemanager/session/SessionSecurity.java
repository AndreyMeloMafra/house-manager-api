package br.com.housemanager.session;

import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.SimpleUrlAuthenticationFailureHandler;
import org.springframework.web.client.RestClientResponseException;

import static org.springframework.security.config.Customizer.withDefaults;

@Configuration(proxyBeanMethods = false)
class SessionSecurity {
    private static final Logger log = LoggerFactory.getLogger(SessionSecurity.class);
    private static final Pattern TOKEN_ERROR_FIELD = Pattern.compile("\"error\"\\s*:\\s*\"([a-z_]+)\"");
    private static final Set<String> LOGGABLE_OAUTH_ERRORS = Set.of(
            "access_denied", "authorization_request_not_found", "invalid_client", "invalid_grant",
            "invalid_id_token", "invalid_request", "invalid_state_parameter", "invalid_token_response",
            "invalid_user_info_response", "server_error");

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http,
            @Value("${app.web.enabled:false}") boolean webEnabled) {
        return http
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/oauth2/**", "/login/**", "/actuator/health", "/error").permitAll()
                        .requestMatchers("/", "/index.html", "/assets/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2Login(login -> {
                    if (webEnabled) {
                        var failureRedirect = new SimpleUrlAuthenticationFailureHandler("/?loginError=1");
                        login.defaultSuccessUrl("/", true).failureHandler((request, response, failure) -> {
                            logOAuthFailure(failure);
                            failureRedirect.onAuthenticationFailure(request, response, failure);
                        });
                    } else {
                        login.defaultSuccessUrl("/api/v1/session");
                    }
                })
                .csrf(withDefaults())
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> unauthorized(response))
                        .accessDeniedHandler((request, response, exception) -> {
                            if (request.getUserPrincipal() == null
                                    && org.springframework.security.core.context.SecurityContextHolder
                                            .getContext().getAuthentication() == null) {
                                unauthorized(response);
                                return;
                            }
                            writeProblem(response, 403, "FORBIDDEN", "Acesso negado");
                        }))
                .build();
    }

    private static void logOAuthFailure(AuthenticationException failure) {
        String oauthCode = failure instanceof OAuth2AuthenticationException oauth
                ? safeOAuthCode(oauth.getError().getErrorCode()) : "unknown";
        String providerCode = "unknown";
        Integer tokenStatus = null;
        for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof OAuth2AuthorizationException authorizationFailure) {
                providerCode = safeOAuthCode(authorizationFailure.getError().getErrorCode());
            }
            if (cause instanceof RestClientResponseException responseFailure) {
                tokenStatus = responseFailure.getStatusCode().value();
                var error = TOKEN_ERROR_FIELD.matcher(responseFailure.getResponseBodyAsString());
                if (error.find()) {
                    providerCode = safeOAuthCode(error.group(1));
                }
                break;
            }
        }
        Throwable rootCause = NestedExceptionUtils.getMostSpecificCause(failure);
        log.warn("OAuth callback failed: code={}, tokenStatus={}, providerCode={}, cause={}",
                oauthCode, tokenStatus, providerCode, rootCause.getClass().getSimpleName());
    }

    private static String safeOAuthCode(String code) {
        return code != null && LOGGABLE_OAUTH_ERRORS.contains(code) ? code : "unknown";
    }

    private static void unauthorized(HttpServletResponse response) throws IOException {
        writeProblem(response, 401, "UNAUTHENTICATED", "Sessão ausente ou expirada");
    }

    private static void writeProblem(HttpServletResponse response, int status, String code, String title)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write("""
                {"title":"%s","status":%d,"code":"%s"}
                """.formatted(title, status, code));
    }
}
