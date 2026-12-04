package br.com.housemanager.session;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

import static org.springframework.security.config.Customizer.withDefaults;

@Configuration(proxyBeanMethods = false)
class SessionSecurity {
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
                        login.defaultSuccessUrl("/", true).failureUrl("/?loginError=1");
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
