package br.com.housemanager.house

import br.com.housemanager.calendar.CalendarChanged
import br.com.housemanager.member.MemberRemoved
import br.com.housemanager.member.MemberRoleChanged
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import spock.lang.Specification
import tools.jackson.databind.json.JsonMapper

class HouseSocketSpec extends Specification {
    def userId = UUID.randomUUID()
    def service = new HouseAccessStub(userId)
    def handler = new HouseSocket(service)
    def houseId = UUID.randomUUID()
    def principal = Stub(OidcUser)
    def authentication = UsernamePasswordAuthenticationToken.authenticated(principal, '', [])
    def http = new MockHttpSession()
    def attributes = [:]
    def received = []
    def closed = []
    def json = JsonMapper.builder().build()
    boolean throwOnSend
    def socket = Stub(WebSocketSession) {
        getId() >> 'test'
        getPrincipal() >> authentication
        getAttributes() >> attributes
        sendMessage(_ as TextMessage) >> { TextMessage message ->
            if (throwOnSend) throw new IOException('simulated disconnection')
            received.add(json.readTree(message.payload))
        }
        close(_ as CloseStatus) >> { CloseStatus status -> closed.add(status) }
    }

    private static class HouseAccessStub extends HouseService {
        final UUID userId
        boolean allowed = true

        HouseAccessStub(UUID userId) {
            super(null, null, null)
            this.userId = userId
        }

        @Override
        UUID identity(OidcUser principal) {
            userId
        }

        @Override
        boolean canAccess(UUID userId, UUID houseId) {
            allowed && this.userId == userId
        }
    }

    def 'autentica e entrega metadados somente enquanto persistirem sessão e vínculo'() {
        given:
        connect()

        when:
        command('subscribe')
        handler.updated(new HouseService.HouseUpdated(houseId, 2))

        then:
        received*.get('type')*.asText() == ['subscribed', 'invalidate']
        received.last().get('eventType').asText() == 'house.updated'
        received.last().get('version').asInt() == 2

        when:
        service.allowed = false
        handler.updated(new HouseService.HouseUpdated(houseId, 3))
        handler.updated(new HouseService.HouseUpdated(houseId, 4))

        then:
        received.size() == 3
        received.last().get('code').asText() == 'SUBSCRIPTION_DENIED'

        when:
        service.allowed = true
        command('subscribe')
        http.invalidate()
        handler.updated(new HouseService.HouseUpdated(houseId, 5))

        then:
        closed == [CloseStatus.POLICY_VIOLATION]
    }

    def 'entrega a exclusão à audiência original sem exigir o vínculo removido'() {
        given:
        connect()
        service.allowed = false
        def id = UUID.randomUUID()

        when:
        handler.deleted(new HouseDeletionDispatcher.Deletion(id, houseId, 2L, [UUID.randomUUID()] as Set))
        handler.deleted(new HouseDeletionDispatcher.Deletion(id, houseId, 2L, [userId] as Set))

        then:
        received.size() == 1
        received[0].get('eventType').asText() == 'house.deleted'
        received[0].get('eventId').asText() == id.toString()
    }

    def 'entrega invalidação da agenda pessoal apenas ao proprietário'() {
        given:
        connect()
        command('subscribe')

        when:
        handler.calendarChanged(new CalendarChanged(houseId, UUID.randomUUID()))
        handler.calendarChanged(new CalendarChanged(houseId, userId))
        handler.calendarChanged(new CalendarChanged(houseId, null))

        then:
        received*.get('type')*.asText() == ['subscribed', 'invalidate', 'invalidate']
        received.drop(1).every { it.eventType.asText() == 'calendar.events.changed' && !it.has('resourceId') }
    }

    def 'avisa a casa correta quando o papel é alterado'() {
        given:
        connect()
        command('subscribe')
        def target = UUID.randomUUID()

        when:
        handler.roleChanged(new MemberRoleChanged(UUID.randomUUID(), target))
        handler.roleChanged(new MemberRoleChanged(houseId, target))

        then:
        received.size() == 2
        received.last().get('eventType').asText() == 'house.member.role_changed'
        received.last().get('resourceId').asText() == target.toString()
        received.last().get('role') == null
    }

    def 'revoga a assinatura da pessoa removida e avisa quem continua vinculado'() {
        given:
        connect()
        command('subscribe')
        def other = UUID.randomUUID()

        when:
        handler.memberRemoved(new MemberRemoved(houseId, other))
        service.allowed = false
        handler.memberRemoved(new MemberRemoved(houseId, userId))
        handler.updated(new HouseService.HouseUpdated(houseId, 3))
        command('subscribe')

        then:
        received*.get('type')*.asText() == ['subscribed', 'invalidate', 'invalidate', 'error']
        received[1].get('resourceId').asText() == other.toString()
        received[2].get('resourceId').asText() == userId.toString()
        received[2].get('eventType').asText() == 'house.member.removed'
        received.last().get('code').asText() == 'SUBSCRIPTION_DENIED'
    }

    def 'recusa assinatura sem vínculo e encerra após perda da sessão'() {
        given:
        connect()
        service.allowed = false

        when:
        command('subscribe')
        handler.handleMessage(socket, new TextMessage('{"houseId":"inválido"}'))
        handler.handleMessage(socket, new TextMessage('ping'))
        http.invalidate()
        handler.handleMessage(socket, new TextMessage('ping'))

        then:
        received*.get('type')*.asText() == ['error', 'error', 'pong']
        received[0].get('code').asText() == 'SUBSCRIPTION_DENIED'
        received[1].get('code').asText() == 'INVALID_COMMAND'
        closed == [CloseStatus.POLICY_VIOLATION]
    }

    def 'remove assinatura e isola falha de envio'() {
        given:
        connect()

        when:
        command('subscribe')
        command('unsubscribe')
        handler.updated(new HouseService.HouseUpdated(houseId, 2))

        then:
        received*.get('type')*.asText() == ['subscribed', 'unsubscribed']

        when:
        command('subscribe')
        throwOnSend = true
        handler.updated(new HouseService.HouseUpdated(houseId, 3))
        handler.afterConnectionClosed(socket, CloseStatus.NORMAL)

        then:
        closed == [CloseStatus.SERVER_ERROR]
    }

    def 'recusa handshake sem principal ou sem sessão HTTP'() {
        given:
        def request = new MockHttpServletRequest()
        def response = new ServletServerHttpResponse(new MockHttpServletResponse())

        expect:
        !handler.beforeHandshake(new ServletServerHttpRequest(request), response, handler, [:])

        when:
        request.setUserPrincipal(authentication)

        then:
        !handler.beforeHandshake(new ServletServerHttpRequest(request), response, handler, [:])
    }

    private void connect() {
        def request = new MockHttpServletRequest()
        request.setUserPrincipal(authentication)
        request.setSession(http)
        http.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, new Object())
        def response = new ServletServerHttpResponse(new MockHttpServletResponse())
        assert handler.beforeHandshake(new ServletServerHttpRequest(request), response, handler, attributes)
        handler.afterHandshake(new ServletServerHttpRequest(request), response, handler, null)
        handler.afterConnectionEstablished(socket)
    }

    private void command(String type) {
        handler.handleMessage(socket, new TextMessage(json.writeValueAsString([type: type, houseId: houseId])))
    }
}
