package br.com.housemanager.calendar

import java.time.LocalDate
import java.time.ZoneId
import org.springframework.core.env.Environment
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import spock.lang.Specification

import static br.com.housemanager.calendar.CalendarProviderClient.Provider.*
import static org.hamcrest.Matchers.startsWith
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*
import static org.springframework.test.web.client.response.MockRestResponseCreators.*

class CalendarProviderSpec extends Specification {
    def 'consulta os calendários do Google e preserva datas civis das ocorrências da semana'() {
        given:
        def builder = RestClient.builder()
        def server = MockRestServiceServer.bindTo(builder).build()
        def client = new CalendarProviderClient(builder.build())
        server.expect(requestTo(startsWith('https://www.googleapis.com/calendar/v3/users/me/calendarList?')))
                .andExpect(header('Authorization', 'Bearer test')).andRespond(withSuccess(
                '{"items":[{"id":"shared","summary":"Agenda da casa"}]}', MediaType.APPLICATION_JSON))
        server.expect(requestTo(startsWith('https://www.googleapis.com/calendar/v3/calendars/shared/events?')))
                .andExpect(method(HttpMethod.GET)).andExpect(queryParam('singleEvents', 'true'))
                .andExpect(queryParam('timeMin', '2026-11-30T03:00:00Z'))
                .andExpect(queryParam('timeMax', '2026-12-07T03:00:00Z'))
                .andRespond(withSuccess('''{"items":[
                    {"id":"one","summary":"Dia inteiro","start":{"date":"2026-12-05"},"end":{"date":"2026-12-06"}},
                    {"id":"two","summary":"Consulta","start":{"dateTime":"2026-12-05T10:00:00-03:00"},
                        "end":{"dateTime":"2026-12-05T10:30:00-03:00"}},
                    {"id":"three","summary":"Excluído","status":"cancelled"}
                ]}''', MediaType.APPLICATION_JSON))

        expect:
        client.calendars(GOOGLE, 'test').getFirst().title() == 'Agenda da casa'
        def events = client.events(GOOGLE, 'test', 'shared', LocalDate.parse('2026-11-30'), ZoneId.of('America/Fortaleza'))
        events*.title() == ['Dia inteiro', 'Consulta']
        events[0].startsOn() == LocalDate.parse('2026-12-05')
        events[1].startsAt().toInstant().toString() == '2026-12-05T13:00:00Z'
        server.verify()
    }

    def 'consulta instâncias do Microsoft no intervalo e trata expiração do acesso'() {
        given:
        def builder = RestClient.builder()
        def server = MockRestServiceServer.bindTo(builder).build()
        def client = new CalendarProviderClient(builder.build())
        server.expect(requestTo(startsWith('https://graph.microsoft.com/v1.0/me/calendars?')))
                .andRespond(withSuccess('{"value":[{"id":"outlook","name":"Agenda"}]}', MediaType.APPLICATION_JSON))
        server.expect(requestTo(startsWith('https://graph.microsoft.com/v1.0/me/calendars/outlook/calendarView?')))
                .andExpect(header('Authorization', 'Bearer token')).andRespond(withSuccess('''{"value":[
                    {"id":"one","subject":"Reunião","start":{"dateTime":"2026-12-06T12:00:00","timeZone":"UTC"},
                        "end":{"dateTime":"2026-12-06T13:00:00","timeZone":"UTC"}}
                ]}''', MediaType.APPLICATION_JSON))
        server.expect(requestTo(startsWith('https://graph.microsoft.com/v1.0/me/calendars?')))
                .andRespond(withUnauthorizedRequest())

        expect:
        client.calendars(MICROSOFT, 'token').getFirst().id() == 'outlook'
        client.events(MICROSOFT, 'token', 'outlook', LocalDate.parse('2026-11-30'), ZoneId.of('America/Fortaleza'))
                .getFirst().title() == 'Reunião'

        when:
        client.calendars(MICROSOFT, 'expired')

        then:
        def failure = thrown(CalendarProblem)
        failure.code == 'CALENDAR_REAUTH_REQUIRED'
        server.verify()
    }

    private static class AdultCalendar extends CalendarService {
        private final UUID owner

        AdultCalendar(UUID owner) {
            super(null, null, null)
            this.owner = owner
        }

        @Override
        UUID authorizeAdult(OidcUser principal, UUID house) { owner }
    }

    def 'usa a origem configurada, a URL do serviço Render ou a porta local para o callback'() {
        given:
        def environment = new MockEnvironment()
                .withProperty('app.calendar.google-client-id', 'client')
                .withProperty('app.calendar.google-client-secret', 'secret')
                .withProperty('RENDER_EXTERNAL_URL', render)
                .withProperty('app.calendar.public-url', configured)
        def connections = new CalendarConnections(new AdultCalendar(UUID.randomUUID()), null, environment)

        expect:
        def result = connections.start(Stub(OidcUser), UUID.randomUUID(), GOOGLE, new MockHttpSession())
        def redirect = UriComponentsBuilder.fromUri(result.authorizationUrl()).build().queryParams.getFirst('redirect_uri')
        java.net.URLDecoder.decode(redirect, java.nio.charset.StandardCharsets.UTF_8) ==
                origin + '/api/v1/calendar/connections/callback/GOOGLE'

        where:
        render                                | configured                     || origin
        ''                                    | ''                             || 'http://localhost:8081'
        'https://app-example.onrender.com'     | ''                             || 'https://app-example.onrender.com'
        'https://app-example.onrender.com'     | 'https://agenda.example.test/' || 'https://agenda.example.test'
    }

    def 'valida o estado uma vez e desconecta a autorização sem expor o token'() {
        given:
        def user = Stub(OidcUser)
        def owner = UUID.randomUUID()
        def house = UUID.randomUUID()
        def calendar = new AdultCalendar(owner)
        def builder = RestClient.builder()
        def server = MockRestServiceServer.bindTo(builder).build()
        def client = new CalendarProviderClient(builder.build())
        server.expect(requestTo('https://oauth2.googleapis.com/token')).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess('{"access_token":"test","expires_in":300}', MediaType.APPLICATION_JSON))
        def environment = Stub(Environment)
        environment.getProperty('app.calendar.public-url') >> 'http://localhost:8081'
        environment.getProperty('app.calendar.google-client-id', '') >> 'client'
        environment.getProperty('app.calendar.google-client-secret', '') >> 'secret'
        def service = new CalendarConnections(calendar, client, environment)
        def session = new MockHttpSession()
        def authorization = service.start(user, house, GOOGLE, session)
        def parameters = UriComponentsBuilder.fromUri(authorization.authorizationUrl()).build().queryParams
        def state = parameters.getFirst('state')

        when:
        service.callback(user, GOOGLE, 'invalid', 'code', session)

        then:
        thrown(CalendarProblem)

        when:
        def redirect = service.callback(user, GOOGLE, state, 'code', session)

        then:
        parameters.getFirst('code_challenge_method') == 'S256'
        redirect.toString().contains('calendarAuthorization=ok')
        service.list(user, house, session).getFirst().status() == 'CONNECTED'

        when:
        service.disconnect(user, house, service.list(user, house, session).getFirst().id(), session)
        service.callback(user, GOOGLE, state, 'code', session)

        then:
        thrown(CalendarProblem)
        service.list(user, house, session).isEmpty()
        server.verify()
    }
}
