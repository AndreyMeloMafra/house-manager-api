package br.com.housemanager.calendar;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;

@Component
class CalendarProviderClient {
    enum Provider {
        GOOGLE("https://accounts.google.com/o/oauth2/v2/auth", "https://oauth2.googleapis.com/token",
                "https://www.googleapis.com/auth/calendar.calendarlist.readonly https://www.googleapis.com/auth/calendar.events.readonly"),
        MICROSOFT("https://login.microsoftonline.com/common/oauth2/v2.0/authorize",
                "https://login.microsoftonline.com/common/oauth2/v2.0/token", "https://graph.microsoft.com/Calendars.ReadBasic");

        final String authorization;
        final String token;
        final String scopes;

        Provider(String authorization, String token, String scopes) {
            this.authorization = authorization;
            this.token = token;
            this.scopes = scopes;
        }

        static Provider parse(String name) {
            try {
                return valueOf(name);
            } catch (IllegalArgumentException invalid) {
                throw CalendarProblem.invalid("Origem de calendário inválida.");
            }
        }
    }

    private static final String GOOGLE = "https://www.googleapis.com/calendar/v3";
    private static final String GRAPH = "https://graph.microsoft.com/v1.0/me";
    private final RestClient web;

    CalendarProviderClient() {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(8));
        this.web = RestClient.builder().requestFactory(factory).build();
    }

    CalendarProviderClient(RestClient web) {
        this.web = web;
    }

    Access exchange(Provider provider, String client, String secret, String redirect, String code, String verifier) {
        var values = new LinkedMultiValueMap<String, String>();
        values.add("grant_type", "authorization_code");
        values.add("client_id", client);
        values.add("client_secret", secret);
        values.add("redirect_uri", redirect);
        values.add("code", code);
        values.add("code_verifier", verifier);
        try {
            JsonNode data = web.post().uri(provider.token).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(values).retrieve().body(JsonNode.class);
            if (data == null || data.path("access_token").asText().isBlank() || data.path("expires_in").asLong() <= 0) {
                throw CalendarProblem.providerUnavailable();
            }
            return new Access(data.path("access_token").asText(), Math.min(3600, data.path("expires_in").asLong()));
        } catch (RestClientException failure) {
            throw CalendarProblem.providerUnavailable();
        }
    }

    List<NamedCalendar> calendars(Provider provider, String token) {
        var google = UriComponentsBuilder.fromUriString(GOOGLE + "/users/me/calendarList")
                .queryParam("minAccessRole", "reader").queryParam("maxResults", 200)
                .queryParam("fields", "nextPageToken,items(id,summary,summaryOverride)");
        var microsoft = UriComponentsBuilder.fromUriString(GRAPH + "/calendars")
                .queryParam("$top", 200).queryParam("$select", "id,name");
        return readPages(provider, token, provider == Provider.GOOGLE ? google : microsoft)
                .stream().filter(item -> !item.path("id").asText().isBlank()).map(item -> {
                    String title = provider == Provider.GOOGLE
                            ? item.path("summaryOverride").asText(item.path("summary").asText()) : item.path("name").asText();
                    return new NamedCalendar(item.path("id").asText(), title.isBlank() ? "Calendário" : title);
                }).toList();
    }

    List<IcalendarFile.Occurrence> events(Provider provider, String token, String calendar, LocalDate week, ZoneId zone) {
        String from = week.atStartOfDay(zone).toInstant().toString();
        String to = week.plusWeeks(1).atStartOfDay(zone).toInstant().toString();
        UriComponentsBuilder url = provider == Provider.GOOGLE
                ? UriComponentsBuilder.fromUriString(GOOGLE + "/calendars").pathSegment(calendar, "events")
                        .queryParam("timeMin", from).queryParam("timeMax", to).queryParam("singleEvents", true)
                        .queryParam("maxResults", 200).queryParam("fields", "nextPageToken,items(id,summary,status,start,end)")
                : UriComponentsBuilder.fromUriString(GRAPH + "/calendars").pathSegment(calendar, "calendarView")
                        .queryParam("startDateTime", from).queryParam("endDateTime", to).queryParam("$top", 200)
                        .queryParam("$select", "id,subject,isAllDay,isCancelled,start,end,originalStartTimeZone");
        // Encode também o sinal '+' dos offsets ISO e os identificadores de calendário como segmentos.
        return readPages(provider, token, url).stream()
                .map(item -> event(provider, token, calendar, item))
                .filter(item -> item != null && item.overlaps(week, zone)).toList();
    }

    private List<JsonNode> readPages(Provider provider, String token, UriComponentsBuilder base) {
        var results = new ArrayList<JsonNode>();
        URI uri = encoded(base);
        for (int pageNumber = 0; uri != null; pageNumber++) {
            if (pageNumber == 10) throw CalendarProblem.invalid("A consulta excede o limite de páginas.");
            JsonNode body = get(uri, token, "UTC", provider);
            JsonNode values = body.path(provider == Provider.GOOGLE ? "items" : "value");
            for (JsonNode value : values) {
                results.add(value);
                if (results.size() > IcalendarFile.MAX_CANDIDATES) {
                    throw CalendarProblem.invalid("A consulta ao calendário excede 200 resultados.");
                }
            }
            String page = body.path(provider == Provider.GOOGLE ? "nextPageToken" : "@odata.nextLink").asText();
            if (page.isBlank()) break;
            if (values.isEmpty() || results.size() == IcalendarFile.MAX_CANDIDATES) {
                throw CalendarProblem.invalid("A consulta ao calendário excede o limite de resultados.");
            }
            uri = provider == Provider.GOOGLE ? encoded(base.cloneBuilder().queryParam("pageToken", page)) : graphPage(page);
        }
        return results;
    }

    private static URI encoded(UriComponentsBuilder builder) {
        return URI.create(builder.build().encode().toUriString().replace("+", "%2B"));
    }

    private static URI graphPage(String url) {
        try {
            URI uri = URI.create(url);
            if ("https".equals(uri.getScheme()) && "graph.microsoft.com".equals(uri.getHost())
                    && uri.getPort() == -1 && uri.getUserInfo() == null && uri.getPath().startsWith("/v1.0/")) return uri;
        } catch (IllegalArgumentException ignored) {
            // A paginação é externa e nunca pode redirecionar o token para outro servidor.
        }
        throw CalendarProblem.providerUnavailable();
    }

    private JsonNode get(URI uri, String token, String zone, Provider provider) {
        try {
            var call = web.get().uri(uri).headers(headers -> headers.setBearerAuth(token));
            if (provider == Provider.MICROSOFT) {
                call.header("Prefer", "outlook.timezone=\"" + zone + "\", IdType=\"ImmutableId\"");
            }
            JsonNode body = call.retrieve().body(JsonNode.class);
            if (body == null) throw CalendarProblem.providerUnavailable();
            return body;
        } catch (RestClientResponseException failure) {
            if (failure.getStatusCode().value() == 401 || failure.getStatusCode().value() == 403) {
                throw CalendarProblem.reauthorize();
            }
            throw CalendarProblem.providerUnavailable();
        } catch (RestClientException failure) {
            throw CalendarProblem.providerUnavailable();
        }
    }

    private IcalendarFile.Occurrence event(Provider provider, String token, String calendar, JsonNode item) {
        String id = item.path("id").asText();
        boolean google = provider == Provider.GOOGLE;
        if (id.isBlank() || "cancelled".equals(item.path("status").asText()) || item.path("isCancelled").asBoolean()) return null;
        String title = IcalendarFile.summary(item.path(google ? "summary" : "subject").asText());
        String key = IcalendarFile.hash(calendar + "\n" + id);
        JsonNode start = item.path("start");
        JsonNode end = item.path("end");
        try {
            boolean allDay = google ? start.has("date") : item.path("isAllDay").asBoolean();
            if (allDay) {
                String zone = item.path("originalStartTimeZone").asText();
                if (!google && !zone.isBlank() && !"UTC".equalsIgnoreCase(zone)) {
                    if (!zone.matches("[A-Za-z0-9_+./ -]{1,80}")) return null;
                    item = get(encoded(UriComponentsBuilder.fromUriString(GRAPH + "/events").pathSegment(id)
                            .queryParam("$select", "start,end")), token, zone, provider);
                    start = item.path("start");
                    end = item.path("end");
                }
                LocalDate first = LocalDate.parse(start.path(google ? "date" : "dateTime").asText().substring(0, 10));
                LocalDate last = LocalDate.parse(end.path(google ? "date" : "dateTime").asText().substring(0, 10));
                return last.isAfter(first) ? new IcalendarFile.Occurrence(key, title, null, null, first, last) : null;
            }
            OffsetDateTime first = dateTime(start, google);
            OffsetDateTime last = dateTime(end, google);
            return last.isAfter(first) ? new IcalendarFile.Occurrence(key, title, first, last, null, null) : null;
        } catch (java.time.DateTimeException | IndexOutOfBoundsException failure) {
            return null;
        }
    }

    private static OffsetDateTime dateTime(JsonNode value, boolean google) {
        String date = value.path("dateTime").asText();
        return google ? OffsetDateTime.parse(date) : LocalDateTime.parse(date).atOffset(ZoneOffset.UTC);
    }

    record Access(String token, long seconds) {}
    record NamedCalendar(String id, String title) {}
}
