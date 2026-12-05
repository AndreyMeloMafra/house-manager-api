package br.com.housemanager.calendar;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpSession;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;

import static br.com.housemanager.calendar.CalendarProviderClient.Provider;

@Service
class CalendarConnections {
    private static final String PENDING = CalendarConnections.class.getName() + ".pending";
    private static final String CONNECTIONS = CalendarConnections.class.getName() + ".connections";

    private final CalendarService calendar;
    private final CalendarProviderClient client;
    private final Environment environment;
    private final SecureRandom random = new SecureRandom();

    CalendarConnections(CalendarService calendar, CalendarProviderClient client, Environment environment) {
        this.calendar = calendar;
        this.client = client;
        this.environment = environment;
    }

    Authorization start(OidcUser user, UUID house, Provider provider, HttpSession session) {
        UUID owner = calendar.authorizeAdult(user, house);
        Credentials credentials = credentials(provider);
        String state = randomValue();
        String verifier = randomValue();
        String redirect = redirect(provider);
        session.setAttribute(PENDING, new Pending(state, verifier, redirect, provider, house, owner, Instant.now().plusSeconds(600)));
        URI url = UriComponentsBuilder.fromUriString(provider.authorization)
                .queryParam("client_id", "{client}").queryParam("redirect_uri", "{redirect}")
                .queryParam("response_type", "code").queryParam("scope", "{scopes}").queryParam("state", state)
                .queryParam("code_challenge", challenge(verifier)).queryParam("code_challenge_method", "S256")
                .encode().buildAndExpand(Map.of("client", credentials.id(), "redirect", redirect, "scopes", provider.scopes))
                .toUri();
        return new Authorization(url);
    }

    URI callback(OidcUser user, Provider provider, String state, String code, HttpSession session) {
        Pending pending;
        synchronized (session) {
            pending = (Pending) session.getAttribute(PENDING);
            if (pending == null || pending.provider() != provider || state == null
                    || !MessageDigest.isEqual(state.getBytes(StandardCharsets.UTF_8), pending.state().getBytes(StandardCharsets.UTF_8))
                    || !pending.expires().isAfter(Instant.now())) {
                throw CalendarProblem.invalid("A autorização expirou ou não corresponde à sessão.");
            }
            session.removeAttribute(PENDING);
        }
        UUID owner = calendar.authorizeAdult(user, pending.house());
        if (!pending.owner().equals(owner)) throw CalendarProblem.unavailable();
        boolean connected = false;
        if (code != null && !code.isBlank()) {
            try {
                var credentials = credentials(provider);
                var token = client.exchange(provider, credentials.id(), credentials.secret(), pending.redirect(), code, pending.verifier());
                var connection = new Connection(UUID.randomUUID(), owner, provider, token.token(), Instant.now().plusSeconds(token.seconds()));
                save(session, provider, connection);
                connected = true;
            } catch (CalendarProblem failure) {
                // O retorno ao aplicativo não inclui o código nem a resposta do provedor.
            }
        }
        return UriComponentsBuilder.fromPath("/").queryParam("calendarImport", pending.house())
                .queryParam("calendarProvider", provider).queryParam("calendarAuthorization", connected ? "ok" : "error")
                .build().toUri();
    }

    List<ConnectionView> list(OidcUser user, UUID house, HttpSession session) {
        UUID owner = calendar.authorizeAdult(user, house);
        return entries(session).values().stream().filter(item -> item.owner().equals(owner))
                .map(item -> new ConnectionView(item.id(), item.provider(),
                        item.expires().isAfter(Instant.now()) ? "CONNECTED" : "REAUTH_REQUIRED")).toList();
    }

    List<CalendarProviderClient.NamedCalendar> calendars(OidcUser user, UUID house, UUID id, HttpSession session) {
        UUID owner = calendar.authorizeAdult(user, house);
        Connection connection = active(owner, id, session);
        return client.calendars(connection.provider(), connection.token());
    }

    void disconnect(OidcUser user, UUID house, UUID id, HttpSession session) {
        UUID owner = calendar.authorizeAdult(user, house);
        synchronized (session) {
            Connection connection = find(owner, id, session);
            save(session, connection.provider(), null);
        }
    }

    Connection active(UUID owner, UUID id, HttpSession session) {
        Connection connection = find(owner, id, session);
        if (!connection.expires().isAfter(Instant.now())) throw CalendarProblem.reauthorize();
        return connection;
    }

    private static Connection find(UUID owner, UUID id, HttpSession session) {
        return entries(session).values().stream().filter(item -> item.owner().equals(owner) && item.id().equals(id)).findFirst()
                .orElseThrow(CalendarProblem::unavailable);
    }

    @SuppressWarnings("unchecked")
    private static Map<Provider, Connection> entries(HttpSession session) {
        Object value = session.getAttribute(CONNECTIONS);
        return value == null ? Map.of() : (Map<Provider, Connection>) value;
    }

    private static void save(HttpSession session, Provider provider, Connection connection) {
        synchronized (session) {
            var items = new EnumMap<Provider, Connection>(Provider.class);
            items.putAll(entries(session));
            if (connection == null) items.remove(provider);
            else items.put(provider, connection);
            session.setAttribute(CONNECTIONS, Map.copyOf(items));
        }
    }

    private Credentials credentials(Provider provider) {
        boolean google = provider == Provider.GOOGLE;
        String prefix = google ? "app.calendar.google-" : "app.calendar.microsoft-";
        boolean reuseGoogleLogin = google && "https://accounts.google.com".equals(environment.getProperty("OIDC_ISSUER"));
        String id = environment.getProperty(prefix + "client-id", reuseGoogleLogin ? environment.getProperty("OIDC_CLIENT_ID", "") : "");
        String secret = environment.getProperty(prefix + "client-secret", reuseGoogleLogin ? environment.getProperty("OIDC_CLIENT_SECRET", "") : "");
        if (id.isBlank() || secret.isBlank()) throw CalendarProblem.notConfigured();
        return new Credentials(id, secret);
    }

    private String redirect(Provider provider) {
        String base = environment.getProperty("app.calendar.public-url");
        if (!StringUtils.hasText(base)) base = environment.getProperty("RENDER_EXTERNAL_URL");
        if (!StringUtils.hasText(base)) base = "http://localhost:8081";
        return UriComponentsBuilder.fromUriString(base).replacePath("/api/v1/calendar/connections/callback/" + provider)
                .replaceQuery(null).fragment(null).build().toUriString();
    }

    private String randomValue() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Credentials(String id, String secret) {}
    private record Pending(String state, String verifier, String redirect, Provider provider, UUID house, UUID owner, Instant expires) {}
    record Authorization(URI authorizationUrl) {}
    record ConnectionView(UUID id, Provider provider, String status) {}
    record Connection(UUID id, UUID owner, Provider provider, String token, Instant expires) {}
}
