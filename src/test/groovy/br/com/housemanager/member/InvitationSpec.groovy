package br.com.housemanager.member

import java.util.concurrent.Executors

import br.com.housemanager.HouseManagerApplication
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import org.testcontainers.postgresql.PostgreSQLContainer
import spock.lang.Specification
import tools.jackson.databind.json.JsonMapper

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch

@SpringBootTest(classes = HouseManagerApplication)
@AutoConfigureMockMvc
class InvitationSpec extends Specification {
    static final JsonMapper JSON = JsonMapper.builder().build()
    static final Set<String> refused = java.util.concurrent.ConcurrentHashMap.newKeySet()
    static PostgreSQLContainer postgres

    @Autowired MockMvc mvc
    @Autowired JdbcClient jdbc

    @TestBean(name = 'clientRegistrationRepository', methodName = 'stubRegistrations')
    ClientRegistrationRepository registrations

    @TestBean(methodName = 'stubMailer')
    InvitationMailer invitationMailer

    static ClientRegistrationRepository stubRegistrations() {
        return { registrationId -> null } as ClientRegistrationRepository
    }

    static InvitationMailer stubMailer() {
        return new InvitationMailer('', 587, '', '', true, '', 'http://localhost:8081/') {
            @Override
            void send(String recipient, String name, UUID id) {
                if (recipient.startsWith('falha+') || refused.contains(recipient)) throw InvitationProblem.delivery()
                assert name == 'Casa teste'
                assert id != null
            }
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        def url = System.getenv('HOUSE_TEST_JDBC_URL')
        if (url) {
            registry.add('spring.datasource.url', { url })
            registry.add('spring.datasource.username', { System.getenv('HOUSE_TEST_DB_USER') })
            registry.add('spring.datasource.password', { System.getenv('HOUSE_TEST_DB_PASSWORD') })
        } else {
            postgres = new PostgreSQLContainer('postgres:17-alpine')
            postgres.start()
            registry.add('spring.datasource.url', postgres::getJdbcUrl)
            registry.add('spring.datasource.username', postgres::getUsername)
            registry.add('spring.datasource.password', postgres::getPassword)
        }
    }

    def cleanupSpec() { postgres?.close() }

    def 'envia convite de sete dias e aceita uma vez pela conta com e-mail verificado'() {
        given:
        def owner = account('criador')
        def guest = account('convidado')
        def id = house(owner)

        when:
        def response = invite(owner, id, guest.toUpperCase(Locale.ROOT), 'VISITOR')
        def issued = body(response)
        def inviteId = issued.get('id').asText()

        then:
        response.status == 201
        issued.get('status').asText() == 'PENDING'
        def expiresAt = java.time.OffsetDateTime.parse(issued.get('expiresAt').asText())
        expiresAt.isAfter(java.time.OffsetDateTime.now().plusDays(7).minusMinutes(1))
        request(get('/api/v1/houses'), guest).status == 200
        body(request(get('/api/v1/houses'), guest)).isEmpty()
        request(get('/api/v1/invitations/{id}', inviteId), account('terceiro')).status == 403
        request(get('/api/v1/invitations/{id}', inviteId), guest, false).status == 403
        body(request(get('/api/v1/invitations/{id}', inviteId), guest)).get('houseName').asText() == 'Casa teste'
        invite(owner, id, guest, 'RESIDENT').status == 409

        when:
        def pool = Executors.newFixedThreadPool(2)
        def action = "/api/v1/invitations/${inviteId}/accept"
        def a = pool.submit({ request(post(action).with(csrf().asHeader()), guest) } as java.util.concurrent.Callable)
        def b = pool.submit({ request(post(action).with(csrf().asHeader()), guest) } as java.util.concurrent.Callable)
        def accepted = a.get()
        def repeated = b.get()

        then:
        accepted.status == 200
        repeated.status == 200
        body(accepted) == body(repeated)
        body(accepted).get('role').asText() == 'VISITOR'
        body(request(get('/api/v1/houses'), guest)).get(0).get('id').asText() == id
        body(request(get('/api/v1/houses/{id}/members', id), owner)).size() == 2
        invite(owner, id, guest, 'RESIDENT').status == 409
        invite(guest, id, account('sem-permissao'), 'RESIDENT').status == 403

        cleanup:
        pool?.shutdownNow()
    }

    def 'recusa, expira e remove convites pendentes junto da casa'() {
        given:
        def owner = account('criador')
        def guest = account('convidado')
        def id = house(owner)
        def declined = body(invite(owner, id, guest, 'CHILD_RESIDENT')).get('id').asText()

        expect:
        request(post('/api/v1/invitations/{id}/decline', declined).with(csrf().asHeader()), guest).status == 204
        request(post('/api/v1/invitations/{id}/accept', declined).with(csrf().asHeader()), guest).status == 409

        when:
        def expired = body(invite(owner, id, guest, 'CHILD_RESIDENT')).get('id').asText()
        jdbc.sql("UPDATE house_invitation SET expires_at = now() - interval '1 day' WHERE id = :id")
            .param('id', UUID.fromString(expired)).update()

        then:
        request(get('/api/v1/invitations/{id}', expired), guest).status == 409
        invite(owner, id, guest, 'CHILD_RESIDENT').status == 201
        request(delete('/api/v1/houses/{id}', id).with(csrf().asHeader()), owner).status == 204
        request(get('/api/v1/invitations/{id}', expired), guest).status == 404
    }

    def 'reenviar expiração renova o prazo e invalida o link anterior uma única vez'() {
        given:
        def owner = account('criador')
        def guest = account('convidado')
        def houseId = house(owner)
        def current = body(invite(owner, houseId, guest, 'VISITOR')).get('id').asText()
        jdbc.sql("UPDATE house_invitation SET expires_at = now() - interval '1 day' WHERE id = :id")
            .param('id', UUID.fromString(current)).update()
        def route = '/api/v1/houses/{houseId}/invitations'
        def pool = Executors.newFixedThreadPool(2)
        def snapshot = body(request(get(route, houseId), owner))

        when:
        def a = pool.submit({ resend(owner, houseId, current) } as java.util.concurrent.Callable)
        def b = pool.submit({ resend(owner, houseId, current) } as java.util.concurrent.Callable)
        def responses = [a.get(), b.get()].sort { it.status }
        def renewed = body(responses[0])
        def newId = renewed.get('id').asText()
        def expires = java.time.OffsetDateTime.parse(renewed.get('expiresAt').asText())
        def cutoff = java.time.OffsetDateTime.now().plusDays(7).minusMinutes(1)

        then:
        snapshot.get(0).get('status').asText() == 'EXPIRED'
        responses*.status == [201, 409]
        newId != current
        renewed.get('role').asText() == 'VISITOR'
        expires.isAfter(cutoff)
        request(post('/api/v1/invitations/{id}/accept', current).with(csrf().asHeader()), guest).status == 409
        request(post('/api/v1/invitations/{id}/accept', newId).with(csrf().asHeader()), guest).status == 200
        request(get(route, houseId), guest).status == 403
        resend(guest, houseId, newId).status == 403
        resend(owner, houseId, newId).status == 409

        cleanup:
        pool?.shutdownNow()
    }

    def 'falha no SMTP no reenvio mantém o convite pendente anterior'() {
        given:
        def owner = account('criador')
        def guest = account('convidado')
        def houseId = house(owner)
        def current = body(invite(owner, houseId, guest, 'RESIDENT')).get('id').asText()
        refused.add(guest)

        expect:
        resend(owner, houseId, current).status == 500
        body(request(get('/api/v1/houses/{id}/invitations', houseId), owner)).size() == 1
        request(get('/api/v1/invitations/{id}', current), guest).status == 200

        cleanup:
        refused.remove(guest)
    }

    private def resend(String owner, String houseId, String invitationId) {
        request(post('/api/v1/houses/{houseId}/invitations/{id}/resend', houseId, invitationId)
            .with(csrf().asHeader()), owner)
    }

    def 'morador promove outro membro infantil e preserva os papéis protegidos'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def child = account('infantil')
        def guest = account('visitante')
        def houseId = house(owner)
        def residentId = join(owner, houseId, resident, 'RESIDENT')
        def childId = join(owner, houseId, child, 'CHILD_RESIDENT')
        def guestId = join(owner, houseId, guest, 'VISITOR')
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()

        expect:
        roleChange(child, houseId, guestId, 'RESIDENT').status == 403
        roleChange(guest, houseId, childId, 'RESIDENT').status == 403
        roleChange(owner, houseId, ownerId, 'RESIDENT').status == 403
        roleChange(owner, houseId, guestId, 'RESIDENT').status == 409
        roleChange(owner, houseId, childId, 'CREATOR_RESIDENT').status == 400
        roleChange(owner, houseId, childId, 'VISITOR').status == 409
        roleChange(resident, houseId, ownerId, 'RESIDENT').status == 409
        roleChange(owner, houseId, UUID.randomUUID().toString(), 'RESIDENT').status == 404

        when:
        def promoted = roleChange(resident, houseId, childId, 'RESIDENT')
        def list = body(request(get('/api/v1/houses/{id}/members', houseId), owner))

        then:
        promoted.status == 200
        body(promoted).get('userId').asText() == childId
        body(promoted).get('role').asText() == 'RESIDENT'
        list.find { row -> row.get('userId').asText() == childId }.get('role').asText() == 'RESIDENT'
        roleChange(owner, houseId, childId, 'RESIDENT').status == 409
        list.find { row -> row.get('userId').asText() == residentId }.get('role').asText() == 'RESIDENT'
    }

    private String join(String owner, String houseId, String recipient, String role) {
        def inviteId = body(invite(owner, houseId, recipient, role)).get('id').asText()
        def accepted = request(post('/api/v1/invitations/{id}/accept', inviteId).with(csrf().asHeader()), recipient)
        assert accepted.status == 200
        body(accepted).get('userId').asText()
    }

    private def roleChange(String actor, String houseId, String target, String role) {
        request(patch('/api/v1/houses/{houseId}/members/{target}/role', houseId, target).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString([role: role])), actor)
    }

    def 'encerra o acesso do visitante e exige um novo convite para ele voltar como Morador'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def guest = account('visitante')
        def child = account('infantil')
        def houseId = house(owner)
        join(owner, houseId, resident, 'RESIDENT')
        def childId = join(owner, houseId, child, 'CHILD_RESIDENT')
        def invitationId = body(invite(owner, houseId, guest, 'VISITOR')).get('id').asText()
        def accept = '/api/v1/invitations/{id}/accept'
        def guestId = body(request(post(accept, invitationId).with(csrf().asHeader()), guest)).get('userId').asText()
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()

        expect:
        remove(child, houseId, guestId).status == 403
        remove(guest, houseId, childId).status == 403
        remove(owner, houseId, ownerId).status == 403
        remove(resident, houseId, ownerId).status == 409
        remove(resident, houseId, UUID.randomUUID().toString()).status == 404
        invite(owner, houseId, guest, 'RESIDENT').status == 409

        when:
        def removed = remove(resident, houseId, guestId)

        then:
        removed.status == 204
        request(get('/api/v1/houses/{id}', houseId), guest).status == 404
        request(get('/api/v1/houses/{id}/members', houseId), guest).status == 404
        body(request(get('/api/v1/houses'), guest)).isEmpty()
        request(post(accept, invitationId).with(csrf().asHeader()), guest).status == 409
        request(get('/api/v1/houses/{id}', houseId), child).status == 200
        remove(resident, houseId, guestId).status == 404

        when:
        def newId = body(invite(owner, houseId, guest, 'RESIDENT')).get('id').asText()

        then:
        request(get('/api/v1/houses/{id}', houseId), guest).status == 404
        body(request(post(accept, newId).with(csrf().asHeader()), guest)).get('role').asText() == 'RESIDENT'
        request(get('/api/v1/houses/{id}', houseId), guest).status == 200
    }

    private def remove(String actor, String houseId, String target) {
        request(delete('/api/v1/houses/{houseId}/members/{target}', houseId, target).with(csrf().asHeader()), actor)
    }

    def 'encerra somente o próprio vínculo e protege a permanência do criador'() {
        given:
        def owner = account('criador')
        def child = account('infantil')
        def remaining = account('morador')
        def outsider = account('sem-vinculo')
        def houseId = house(owner)
        def otherHouse = house(child)
        join(owner, houseId, child, 'CHILD_RESIDENT')
        join(owner, houseId, remaining, 'RESIDENT')
        def path = '/api/v1/houses/{id}/members/me'

        expect:
        request(delete(path, houseId).with(csrf().asHeader()), owner).status == 409
        request(delete(path, houseId).with(csrf().asHeader()), outsider).status == 404
        request(delete(path, houseId), child).status == 403

        when:
        def response = request(delete(path, houseId).with(csrf().asHeader()), child)
        def accessible = body(request(get('/api/v1/houses'), child))
        def roster = body(request(get('/api/v1/houses/{id}/members', houseId), owner))

        then:
        response.status == 204
        accessible.size() == 1
        accessible.get(0).get('id').asText() == otherHouse
        roster.collect { it.get('role').asText() } == ['CREATOR_RESIDENT', 'RESIDENT']
        request(get('/api/v1/houses/{id}', houseId), child).status == 404
        request(get('/api/v1/houses/{id}', houseId), remaining).status == 200
        request(delete(path, houseId).with(csrf().asHeader()), child).status == 404
    }

    def 'recusa e-mail e papel inválidos e reverte o convite quando SMTP falha'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def address = account('falha')

        expect:
        invite(owner, id, 'invalido', 'RESIDENT').status == 400
        invite(owner, id, account('qualquer'), 'CREATOR_RESIDENT').status == 400
        invite(owner, id, address, 'RESIDENT').status == 500
        invite(owner, id, address, 'RESIDENT').status == 500
    }

    def 'adiciona compras esporádicas e recorrentes e filtra a lista compartilhada'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def guest = account('visitante')
        def id = house(owner)
        join(owner, id, resident, 'RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/shopping-items'

        when:
        def sporadic = shopping(owner, id, '{"name":" Arroz "}')
        def recurring = shopping(resident, id, '{"name":"Tomate","recurring":true,"replenishmentDays":7,"quantity":1.5,"unit":"kg","category":"Hortifruti","notes":"Maduro","priority":"HIGH","estimatedAmountMinor":800}')

        then:
        sporadic.status == 201
        sporadic.getHeader('ETag') == '"1"'
        body(sporadic).get('name').asText() == 'Arroz'
        !body(sporadic).get('recurring').asBoolean()
        !body(sporadic).has('replenishmentDays')
        recurring.status == 201
        body(recurring).get('status').asText() == 'TO_BUY'
        body(recurring).get('replenishmentDays').asInt() == 7
        body(request(get(path, id), guest)).size() == 2
        body(request(get(path, id).param('status', 'TO_BUY').param('recurring', 'true'), guest)).collect {
            it.get('name').asText()
        } == ['Tomate']
        body(request(get(path, id).param('status', 'PURCHASED'), guest)).isEmpty()
        request(get(path, id).param('status', 'OTHER'), guest).status == 400
        request(get(path, id).param('recurring', 'invalid'), guest).status == 400
        request(get(path, id), account('externo')).status == 404
        shopping(guest, id, '{"name":"Leite"}').status == 403
        shopping(owner, UUID.randomUUID().toString(), '{"name":"Leite"}').status == 404
    }

    def 'valida os dados da compra antes de gravar'() {
        given:
        def owner = account('criador')
        def id = house(owner)

        expect:
        [
            '{', '[]', '{}', '{"name":" "}', '{"name":2}', '{"name":"Arroz","unit":" "}',
            '{"name":"Arroz","status":"PURCHASED"}', '{"name":"Arroz","priority":"INVALID"}',
            '{"name":"Arroz","recurring":"true"}', '{"name":"Arroz","recurring":true}',
            '{"name":"Arroz","recurring":true,"replenishmentDays":0}',
            '{"name":"Arroz","recurring":true,"replenishmentDays":2147483648}',
            '{"name":"Arroz","replenishmentDays":7}', '{"name":"Arroz","replenishmentDays":1.5}',
            '{"name":"Arroz","estimatedAmountMinor":-1}', '{"name":"Arroz","quantity":"1"}',
            '{"name":"Arroz","quantity":0}'
        ].every { shopping(owner, id, it).status == 400 }
        body(request(get('/api/v1/houses/{id}/shopping-items', id), owner)).isEmpty()
    }

    def 'consulta compras da casa e devolve recorrentes vencidos uma única vez'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def other = house(owner)
        def path = '/api/v1/houses/{id}/shopping-items'
        def active = body(shopping(owner, id, '{"name":"Tomate","recurring":true,"replenishmentDays":7}')).get('id').asText()
        def due = body(shopping(owner, id, '{"name":"Leite","recurring":true,"replenishmentDays":7}')).get('id').asText()
        def sporadic = body(shopping(owner, id, '{"name":"Arroz"}')).get('id').asText()
        assert shopping(owner, other, '{"name":"Somente na outra casa"}').status == 201
        jdbc.sql("UPDATE house SET time_zone = 'America/Manaus' WHERE id = :id").param('id', UUID.fromString(id)).update()
        jdbc.sql("""
            UPDATE shopping_item SET status = 'PURCHASED', last_purchased_at = now() - interval '7 days',
                replenishes_at = CASE WHEN id = :active THEN now() + interval '1 hour'
                                      WHEN id = :due THEN now() ELSE NULL END, version = 2
            WHERE house_id = :house
            """).param('active', UUID.fromString(active)).param('due', UUID.fromString(due))
            .param('house', UUID.fromString(id)).update()

        when:
        def bought = request(get(path, id).param('status', 'PURCHASED'), owner)
        def pending = body(request(get(path, id).param('status', 'TO_BUY'), owner))

        then:
        bought.status == 200
        bought.getHeader('X-House-Time-Zone') == 'America/Manaus'
        body(bought).collect { it.get('id').asText() } as Set == [active, sporadic] as Set
        body(bought).find { it.get('id').asText() == active }.has('replenishesAt')
        !body(bought).find { it.get('id').asText() == sporadic }.has('replenishesAt')
        pending.size() == 1
        pending[0].get('id').asText() == due
        pending[0].get('version').asLong() == 3
        pending[0].has('lastPurchasedAt')
        !pending[0].has('replenishesAt')
        body(request(get(path, id), owner)).size() == 3
        jdbc.sql("SELECT count(*) FROM shopping_item_outbox WHERE item_id = :id")
            .param('id', UUID.fromString(due)).query(Long).single() == 1
    }

    def 'edita compras com ETag e mantém um único prazo por ciclo'() {
        given:
        def owner = account('criador')
        def visitor = account('visitante')
        def id = house(owner)
        join(owner, id, visitor, 'VISITOR')
        def item = body(shopping(owner, id, '{"name":"Tomate","quantity":1.5,"recurring":true,"replenishmentDays":7}')).get('id').asText()
        def path = '/api/v1/houses/{id}/shopping-items/{item}'

        when:
        def initial = request(get(path, id, item), visitor)
        def bought = editShopping(owner, id, item, '"1"', '{"status":"PURCHASED"}')
        def repeated = editShopping(owner, id, item, '"2"', '{"status":"PURCHASED"}')

        then:
        initial.status == 200
        initial.getHeader('ETag') == '"1"'
        bought.status == 200
        bought.getHeader('ETag') == '"2"'
        repeated.status == 200
        repeated.getHeader('ETag') == '"2"'
        body(repeated) == body(bought)
        java.time.Duration.between(
            java.time.OffsetDateTime.parse(body(bought).get('lastPurchasedAt').asText()),
            java.time.OffsetDateTime.parse(body(bought).get('replenishesAt').asText())
        ).toHours() == 168

        when:
        def edited = editShopping(owner, id, item, '"2"', '{"name":"Tomate maduro","replenishmentDays":3}')
        def sporadic = editShopping(owner, id, item, '"3"', '{"recurring":false}')
        def returned = editShopping(owner, id, item, '"4"', '{"status":"TO_BUY"}')
        def repurchased = editShopping(owner, id, item, '"5"', '{"recurring":true,"replenishmentDays":2,"status":"PURCHASED"}')

        then:
        edited.status == 200
        body(edited).get('lastPurchasedAt') == body(bought).get('lastPurchasedAt')
        body(edited).get('quantity').decimalValue() == 1.5
        body(edited).get('replenishmentDays').asInt() == 3
        sporadic.status == 200
        !body(sporadic).has('replenishesAt')
        !body(sporadic).has('replenishmentDays')
        body(returned).get('status').asText() == 'TO_BUY'
        repurchased.status == 200
        body(repurchased).get('lastPurchasedAt') != body(bought).get('lastPurchasedAt')
        body(repurchased).has('replenishesAt')

        and:
        editShopping(owner, id, item, null, '{"name":"Novo"}').status == 428
        editShopping(owner, id, item, '"1"', '{"name":"Novo"}').status == 412
        editShopping(owner, id, item, '"6"', '{}').status == 400
        editShopping(owner, id, item, '"6"', '{"status":"INVALID"}').status == 400
        editShopping(owner, id, item, '"6"', '{"recurring":false,"replenishmentDays":7}').status == 400
        editShopping(visitor, id, item, '"6"', '{"status":"TO_BUY"}').status == 403
        request(get(path, house(owner), item), owner).status == 404
        body(request(get(path, id, item), owner)).get('name').asText() == 'Tomate maduro'
    }

    def 'recalcula o prazo da compra confirmada e devolve o item quando o novo prazo já venceu'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def item = body(shopping(owner, id, '{"name":"Leite"}')).get('id').asText()
        jdbc.sql("""
            UPDATE shopping_item SET status = 'PURCHASED', last_purchased_at = now() - interval '3 days'
            WHERE id = :id
            """).param('id', UUID.fromString(item)).update()

        when:
        def edited = editShopping(owner, id, item, '"1"', '{"recurring":true,"replenishmentDays":2}')

        then:
        edited.status == 200
        body(edited).get('status').asText() == 'TO_BUY'
        body(edited).get('id').asText() == item
        body(edited).get('replenishmentDays').asInt() == 2
        body(edited).has('lastPurchasedAt')
        !body(edited).has('replenishesAt')
    }

    private def editShopping(String user, String id, String item, String etag, String payload) {
        def builder = patch('/api/v1/houses/{id}/shopping-items/{item}', id, item).with(csrf().asHeader())
            .contentType('application/json').content(payload)
        if (etag != null) builder.header('If-Match', etag)
        request(builder, user)
    }

    def 'remove a compra recorrente da casa e cancela a reposição com uma única invalidação'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def visitor = account('visitante')
        def id = house(owner)
        def other = house(owner)
        join(owner, id, resident, 'RESIDENT')
        join(owner, id, visitor, 'VISITOR')
        def created = shopping(owner, id, '{"name":"Tomate","recurring":true,"replenishmentDays":7}')
        def item = body(created).get('id').asText()
        def path = '/api/v1/houses/{id}/shopping-items/{item}'
        assert editShopping(resident, id, item, '"1"', '{"status":"PURCHASED"}').status == 200

        expect:
        request(delete(path, id, item).header('If-Match', '"2"'), resident).status == 403
        removeShopping(visitor, id, item, '"2"').status == 403
        removeShopping(owner, other, item, '"2"').status == 404
        removeShopping(resident, id, item, null).status == 428
        removeShopping(resident, id, item, '"1"').status == 412
        body(request(get(path, id, item), owner)).has('replenishesAt')
        removeShopping(resident, id, item, '"2"').status == 204
        request(get(path, id, item), owner).status == 404
        removeShopping(resident, id, item, '"2"').status == 404
        body(request(get('/api/v1/houses/{id}/shopping-items', id), visitor)).isEmpty()
        jdbc.sql("SELECT count(*) FROM shopping_item WHERE id = :id")
            .param('id', UUID.fromString(item)).query(Long).single() == 0
        jdbc.sql("SELECT version FROM shopping_item_outbox WHERE item_id = :id AND event_type = 'shopping.item.deleted'")
            .param('id', UUID.fromString(item)).query(Long).list() == [3L]
    }

    private def removeShopping(String user, String id, String item, String etag) {
        def builder = delete('/api/v1/houses/{id}/shopping-items/{item}', id, item).with(csrf().asHeader())
        if (etag != null) builder.header('If-Match', etag)
        request(builder, user)
    }

    private def shopping(String user, String id, String payload) {
        request(post('/api/v1/houses/{id}/shopping-items', id).with(csrf().asHeader())
            .contentType('application/json').content(payload), user)
    }

    def 'cadastra tarefas eventuais e recorrentes, filtra atribuições e limpa vínculos encerrados'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def child = account('infantil')
        def visitor = account('visitante')
        def id = house(owner)
        def residentId = join(owner, id, resident, 'RESIDENT')
        def childId = join(owner, id, child, 'CHILD_RESIDENT')
        def visitorId = join(owner, id, visitor, 'VISITOR')
        def path = '/api/v1/houses/{id}/tasks'

        when:
        def plain = task(owner, id, [title: ' Arrumar a sala '])
        def assigned = task(resident, id, [title: 'Limpar o fogão', room: 'Cozinha', description: 'Limpar também a grade',
            assigneeIds: [residentId, childId], repeatEveryDays: 7, dueOn: '2027-01-03'])

        then:
        plain.status == 201
        plain.getHeader('ETag') == '"1"'
        body(plain).get('title').asText() == 'Arrumar a sala'
        body(plain).get('status').asText() == 'OPEN'
        body(plain).get('assigneeIds').isEmpty()
        !body(plain).has('repeatEveryDays')
        assigned.status == 201
        body(assigned).get('nextDueOn').asText() == '2027-01-03'
        body(assigned).get('room').asText() == 'Cozinha'
        body(assigned).get('repeatEveryDays').asInt() == 7
        body(request(get(path, id), visitor)).size() == 2
        body(request(get(path, id).param('scope', 'UNASSIGNED'), visitor))[0] == body(plain)
        body(request(get(path, id).param('scope', 'MINE'), resident))[0] == body(assigned)
        body(request(get(path, id).param('scope', 'MINE'), child))[0] == body(assigned)
        body(request(get(path, id).param('scope', 'MINE'), owner)).isEmpty()
        body(request(get(path, house(owner)), owner)).isEmpty()
        request(get(path, id), account('externo')).status == 404
        request(get(path, id).param('scope', 'INVALID'), owner).status == 400
        task(child, id, [title: 'Bloqueada']).status == 403
        task(visitor, id, [title: 'Bloqueada']).status == 403
        task(owner, id, [title: 'Bloqueada', assigneeIds: [visitorId]]).status == 400
        task(owner, id, [title: 'Bloqueada', assigneeIds: [UUID.randomUUID().toString()]]).status == 400

        when:
        def removed = request(delete('/api/v1/houses/{id}/members/{userId}', id, childId).with(csrf().asHeader()), owner)
        def remaining = body(request(get(path, id).param('scope', 'MINE'), resident))[0]

        then:
        removed.status == 204
        remaining.get('assigneeIds').size() == 1
        remaining.get('assigneeIds').get(0).asText() == residentId
        task(owner, id, [title: 'Vínculo encerrado', assigneeIds: [childId]]).status == 400
    }

    def 'rejeita dados de tarefa inválidos sem gravar'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def path = '/api/v1/houses/{id}/tasks'
        def person = UUID.randomUUID().toString()

        expect:
        [
            [:], [title: ' '], [title: 2], [title: 'Tarefa', description: ' '],
            [title: 'Tarefa', status: 'OPEN'], [title: 'Tarefa', repeatEveryDays: 0],
            [title: 'Tarefa', repeatEveryDays: 2.5], [title: 'Tarefa', repeatEveryDays: 2147483648L],
            [title: 'Tarefa', dueOn: '2027-02-29'], [title: 'Tarefa', dueOn: '+10000-01-01'],
            [title: 'Tarefa', assigneeIds: 'texto'], [title: 'Tarefa', assigneeIds: [42]],
            [title: 'Tarefa', assigneeIds: ['invalido']], [title: 'Tarefa', assigneeIds: [person, person]]
        ].every { task(owner, id, it).status == 400 }
        body(request(get(path, id), owner)).isEmpty()
    }

    def 'consulta somente tarefas abertas da casa e informa o fuso da casa ativa'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def id = house(owner)
        def otherHouse = house(owner)
        def residentId = join(owner, id, resident, 'RESIDENT')
        def path = '/api/v1/houses/{id}/tasks'
        def done = body(task(owner, id, [title: 'Eventual concluída'])).get('id').asText()
        assert task(owner, id, [title: 'Sem responsável']).status == 201
        assert task(owner, id, [title: 'Apenas morador', assigneeIds: [residentId], repeatEveryDays: 3, dueOn: '2099-06-14']).status == 201
        assert task(owner, otherHouse, [title: 'Outra casa']).status == 201
        jdbc.sql("UPDATE house_task SET status = 'COMPLETED' WHERE id = :id")
            .param('id', UUID.fromString(done)).update()
        jdbc.sql("UPDATE house SET time_zone = 'America/Manaus' WHERE id = :id")
            .param('id', UUID.fromString(id)).update()

        when:
        def response = request(get(path, id), owner)

        then:
        response.status == 200
        response.getHeader('X-House-Time-Zone') == 'America/Manaus'
        body(response).collect { it.get('title').asText() } == ['Apenas morador', 'Sem responsável']
        body(response).get(0).get('nextDueOn').asText() == '2099-06-14'
        body(response).every { it.get('status').asText() == 'OPEN' }
        body(request(get(path, id).param('scope', 'MINE'), owner)).isEmpty()
        body(request(get(path, id).param('scope', 'MINE'), resident)).get(0).get('title').asText() == 'Apenas morador'
        body(request(get(path, id).param('scope', 'UNASSIGNED'), resident)).get(0).get('title').asText() == 'Sem responsável'
    }

    def 'conclui tarefa de outro morador, repete confirmação sem duplicar e restaura a ocorrência anterior'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def visitor = account('visitante')
        def id = house(owner)
        def residentId = join(owner, id, resident, 'RESIDENT')
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()
        join(owner, id, visitor, 'VISITOR')
        def recurring = body(task(owner, id, [title: 'Fogão', repeatEveryDays: 7, dueOn: '2027-01-05', assigneeIds: [residentId]]))
        def taskId = recurring.get('id').asText()

        when:
        def first = completeTask(owner, id, taskId, 'first', '2027-01-05', '"1"')
        def firstId = body(first).get('id').asText()
        def next = completeTask(resident, id, taskId, 'second', '2027-01-12', '"2"')
        def secondId = body(next).get('id').asText()

        then:
        first.status == 201
        body(first).get('completedBy').asText() == ownerId
        body(first).get('nextDueOn').asText() == '2027-01-12'
        next.status == 201
        body(next).get('nextDueOn').asText() == '2027-01-19'
        body(completeTask(owner, id, taskId, 'first', '2027-01-05', '"1"')) == body(first)
        completeTask(owner, id, taskId, 'first', '2027-01-06').status == 409
        completeTask(owner, id, taskId, 'stale', '2027-01-19', '"2"').status == 409
        completeTask(owner, id, taskId, 'duplicate', '2027-01-12').status == 409
        completeTask(owner, id, taskId, null, '2027-01-20').status == 400
        completeTask(owner, id, taskId, 'malformed', 'invalid').status == 400
        completeTask(visitor, id, taskId, 'visitor', '2027-01-19').status == 403
        completeTask(owner, house(owner), taskId, 'foreign', '2027-01-19').status == 404
        reopenTask(owner, id, taskId, firstId).status == 409

        when:
        def reopened = reopenTask(owner, id, taskId, secondId)

        then:
        reopened.status == 200
        body(reopened).get('nextDueOn').asText() == '2027-01-12'
        body(reopened).get('lastCompletedOn').asText() == '2027-01-05'
        body(reopened).get('lastCompletionId').asText() == firstId
        reopenTask(owner, id, taskId, secondId).status == 409
        jdbc.sql("SELECT count(*) FROM house_task_completion WHERE id = :id AND reopened_at IS NOT NULL")
            .param('id', UUID.fromString(secondId)).query(Long).single() == 1
        request(delete('/api/v1/houses/{id}', id).with(csrf().asHeader()), owner).status == 204
    }

    def 'reabre tarefa eventual e devolve a atividade à lista de pendências'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def path = '/api/v1/houses/{id}/tasks'
        def taskId = body(task(owner, id, [title: 'Despensa', dueOn: '2027-01-08'])).get('id').asText()

        when:
        def completed = completeTask(owner, id, taskId, 'first', '2027-01-08')

        then:
        completed.status == 201
        !body(completed).has('nextDueOn')
        body(request(get(path, id), owner)).isEmpty()
        completeTask(owner, id, taskId, 'second', '2027-01-09').status == 409

        when:
        def reopened = reopenTask(owner, id, taskId, body(completed).get('id').asText())

        then:
        reopened.status == 200
        body(reopened).get('status').asText() == 'OPEN'
        body(reopened).get('nextDueOn').asText() == '2027-01-08'
        !body(reopened).has('lastCompletionId')
        body(request(get(path, id), owner)).size() == 1
        completeTask(owner, id, taskId, 'new-cycle', '2027-01-08').status == 201
    }

    def 'aceita somente uma confirmação simultânea da mesma ocorrência'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def id = house(owner)
        join(owner, id, resident, 'RESIDENT')
        def taskId = body(task(owner, id, [title: 'Limpar armário', repeatEveryDays: 7])).get('id').asText()
        def pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        def ready = new java.util.concurrent.CyclicBarrier(2)

        when:
        def results = [owner, resident].collect { actor ->
            pool.submit({
                ready.await(5, java.util.concurrent.TimeUnit.SECONDS)
                completeTask(actor, id, taskId, 'concorrente', '2027-01-05', '"1"').status
            } as java.util.concurrent.Callable<Integer>)
        }.collect { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }.sort()

        then:
        results == [201, 409]
        jdbc.sql("SELECT count(*) FROM house_task_completion WHERE task_id = :id")
            .param('id', UUID.fromString(taskId)).query(Long).single() == 1

        cleanup:
        pool?.shutdownNow()
    }

    private def completeTask(String actor, String id, String taskId, String key, String day, String etag = null) {
        def builder = post('/api/v1/houses/{id}/tasks/{task}/completions', id, taskId).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString([completedOn: day]))
        if (key != null) builder.header('Idempotency-Key', key)
        if (etag != null) builder.header('If-Match', etag)
        request(builder, actor)
    }

    private def reopenTask(String actor, String id, String taskId, String completionId) {
        request(post('/api/v1/houses/{id}/tasks/{task}/completions/{completion}/reopen', id, taskId, completionId)
            .with(csrf().asHeader()), actor)
    }

    private def task(String actor, String id, Map payload) {
        request(post('/api/v1/houses/{id}/tasks', id).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString(payload)), actor)
    }

    def 'importa somente itens válidos de compras uma vez e rejeita visitantes'() {
        given:
        def owner = account('compras')
        def visitor = account('visitante')
        def id = house(owner)
        join(owner, id, visitor, 'VISITOR')
        def path = '/api/v1/houses/{id}/shopping-items/imports'
        def csv = ['Lista de compras', 'Item;Quantidade;Recorrente?;Prazo de reposição;Status de compra;Valor estimado (R$);Observações',
            'Café;1,5;Sim;;Comprado;R$ 9,99;', 'Leite;1;Sim;0;A comprar;;', 'Café;1,5;Sim;;Comprado;R$ 9,99;', 'Arroz;;Não;;A comprar;;'].join('\n')
        def file = new org.springframework.mock.web.MockMultipartFile('file', 'compras.csv', 'text/csv', csv.getBytes('UTF-8'))
        def form = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.&multipart
        def session = new org.springframework.mock.web.MockHttpSession()

        when:
        def preview = request(form(path, id).file(file).param('defaultDays', '7').session(session).with(csrf().asHeader()), owner)
        def data = body(preview)

        then:
        preview.status == 200
        data.valid.asInt() == 2
        data.rejected.asInt() == 1
        data.ignored.asInt() == 1
        data.rows[1].line.asInt() == 4
        data.rows[1].field.asText() == 'prazo de reposição'
        request(form(path, id).file(file).with(csrf().asHeader()), visitor).status == 403
        body(request(get('/api/v1/houses/{id}/shopping-items', id), owner)).size() == 0

        when:
        def confirm = { request(post(path + '/{preview}/confirm', id, data.id.asText()).session(session).with(csrf().asHeader()), owner) }
        def imported = confirm()
        def repeated = confirm()
        def items = body(request(get('/api/v1/houses/{id}/shopping-items', id), owner))

        then:
        imported.status == 200
        body(imported).imported.asInt() == 2
        body(repeated) == body(imported)
        items.size() == 2
        items.find { it.name.asText() == 'Café' }.replenishmentDays.asInt() == 7
        items.find { it.name.asText() == 'Café' }.status.asText() == 'PURCHASED'
        !items.find { it.name.asText() == 'Arroz' }.recurring.asBoolean()
    }

    def 'planeja recorrência e orçamento e protege comprovantes e importação'() {
        given:
        def owner = account('financeiro')
        def visitor = account('visitante')
        def id = house(owner)
        join(owner, id, visitor, 'VISITOR')
        def date = java.time.LocalDate.now().plusDays(2)
        def month = date.toString().take(7)
        def actor = body(request(get('/api/v1/session'), owner)).userId.asText()
        def base = '/api/v1/houses/{id}/finance'
        def draft = [description: 'Internet', category: 'Moradia', kind: 'FIXED', amountMinor: 10000,
            responsibleId: actor, shared: true]

        when:
        def seriesResponse = expense(post(base + '/planning/series', id), owner,
            [expense: draft, startsOn: date.toString(), frequency: 'WEEKLY', tags: 'mensal'])
        def seriesId = body(seriesResponse).id.asText()
        def target = base + '/planning/series/{series}/generate'
        def generate = { expense(post(target, id, seriesId).param('until', date.plusWeeks(1).toString()), owner, [:]) }
        def initial = generate()
        def repeated = generate()
        def expenses = body(request(get(base + '/expenses', id), owner))
        def expenseId = expenses[0].id.asText()

        then:
        seriesResponse.status == 201
        body(initial).created.asInt() == 1
        body(repeated).created.asInt() == 0
        expenses.size() == 2
        expenses[0].tags.asText() == 'mensal'

        when:
        def budget = expense(put(base + '/planning/budget/{month}', id, month), owner, [limitMinor: 50000])
        def reportPath = base + '/planning/evolution'
        def report = request(get(reportPath, id).param('from', month).param('to', month).param('kind', 'FIXED'), owner)
        def reportMonth = body(report)[0]

        then:
        budget.status == 204
        report.status == 200
        reportMonth.expensesMinor.asLong() >= 10000
        reportMonth.allocationStatus.asText() == 'PENDING'
        reportMonth.budgets[0].remainingMinor.asLong() == 50000 - reportMonth.expensesMinor.asLong()
        request(get(reportPath, id).param('from', month).param('to', month), visitor).status == 403

        when:
        def receiptPath = base + '/expenses/{expense}/receipts'
        def multipart = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.&multipart
        def pdf = '%PDF-1.4'.getBytes('UTF-8')
        def attachment = new org.springframework.mock.web.MockMultipartFile('file', 'recibo.pdf', 'application/pdf', pdf)
        def upload = request(multipart(receiptPath, id, expenseId).file(attachment).with(csrf().asHeader()), owner)
        def receiptId = body(upload).id.asText()
        def download = request(get(receiptPath + '/{receipt}', id, expenseId, receiptId), owner)

        then:
        upload.status == 201
        download.status == 200
        download.getHeader('Cache-Control') == 'no-store'
        download.contentAsByteArray.toList() == pdf.toList()
        request(get(receiptPath + '/{receipt}', id, expenseId, receiptId), visitor).status == 403

        when:
        def csv = ['descrição;tipo;categoria;valor;vencimento;compartilhada;responsável;Parte · Variável;Parte · Variável',
            'Compras;variável;Alimentação;10,50;;sim;' + actor + ';–;–',
            'Erro;variável;Moradia;inválido;;não;' + actor + ';–;–',
            'Compras;variável;Alimentação;10,50;;sim;' + actor + ';–;–'].join('\n')
        def file = new org.springframework.mock.web.MockMultipartFile('file', 'custos.csv', 'text/csv', csv.getBytes('UTF-8'))
        def session = new org.springframework.mock.web.MockHttpSession()
        def importPath = base + '/imports'
        def preview = request(multipart(importPath, id).file(file).session(session).with(csrf().asHeader()), owner)
        def previewBody = body(preview)
        def confirm = { request(post(importPath + '/{preview}/confirm', id, previewBody.id.asText())
            .session(session).with(csrf().asHeader()), owner) }

        then:
        preview.status == 200
        previewBody.valid.asInt() == 1
        previewBody.rejected.asInt() == 1
        previewBody.ignored.asInt() == 1
        previewBody.rows[1].line.asInt() == 3
        previewBody.rows[1].field.asText() == 'valor'

        when:
        def imported = confirm()
        def redelivered = confirm()

        then:
        imported.status == 200
        body(imported).imported.asInt() == 1
        body(redelivered) == body(imported)
        body(request(get(base + '/expenses', id), owner)).findAll { it.description.asText() == 'Compras' }.size() == 1
    }

    def 'registra e edita despesas de outro morador com auditoria e isolamento da casa'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def child = account('infantil')
        def visitor = account('visitante')
        def id = house(owner)
        def responsible = join(owner, id, resident, 'RESIDENT')
        def childId = join(owner, id, child, 'CHILD_RESIDENT')
        join(owner, id, visitor, 'VISITOR')
        def other = house(owner)
        def path = '/api/v1/houses/{id}/finance/expenses'
        def payload = [description: 'Energia', category: 'Moradia', kind: 'VARIABLE', amountMinor: 16820,
            responsibleId: responsible, shared: true, dueOn: '2027-01-10']

        when:
        def created = expense(post(path, id), owner, payload)
        def expenseId = body(created).get('id').asText()
        def edited = expense(patch(path + '/{expense}', id, expenseId), resident, [description: 'Energia corrigida', amountMinor: 17200])

        then:
        created.status == 201
        edited.status == 200
        body(edited).get('amountMinor').asLong() == 17200
        body(edited).get('paymentStatus').asText() == 'PENDING'
        body(edited).get('responsibleId').asText() == responsible
        body(request(get(path, id).param('month', '2027-01'), resident)).size() == 1
        body(request(get(path, other), owner)).isEmpty()
        request(get(path, id).param('month', '2027-13'), owner).status == 400
        request(get(path, id), child).status == 403
        request(get(path, id), visitor).status == 403
        request(get(path, id), account('externo')).status == 404
        expense(post(path, id), visitor, payload).status == 403
        expense(post(path, id), owner, payload + [responsibleId: childId]).status == 400
        expense(patch(path + '/{expense}', other, expenseId), owner, [amountMinor: 10]).status == 404
        expense(patch(path + '/{expense}', id, expenseId), owner, [amountMinor: -1]).status == 400
        jdbc.sql("SELECT actor_id FROM finance_expense_audit WHERE expense_id = :id AND action = 'EXPENSE_EDITED'")
            .param('id', UUID.fromString(expenseId)).query(UUID).single().toString() == responsible

        when:
        def undated = expense(patch(path + '/{expense}', id, expenseId), owner, [dueOn: null])

        then:
        undated.status == 200
        !body(undated).has('dueOn')
        body(undated).get('dueStatus').asText() == 'NO_DUE_DATE'
        body(request(get(path, id).param('month', '2027-01'), owner)).isEmpty()
        body(request(get(path, id), owner)).size() == 1
    }

    def 'recusa despesas com campos ausentes ou valores inválidos'() {
        given:
        def owner = account('criador')
        def id = house(owner)
        def path = '/api/v1/houses/{id}/finance/expenses'
        def userId = body(request(get('/api/v1/session'), owner)).get('userId').asText()
        def valid = [description: 'Energia', category: 'Moradia', kind: 'VARIABLE', amountMinor: 1,
            responsibleId: userId, shared: true]

        expect:
        [[:], valid + [description:' '], valid + [kind:'INVALID'], valid + [amountMinor:1.5],
            valid + [shared:'true'], valid + [responsibleId:'invalid'], valid + [dueOn:'2027-02-31'],
            valid + [dueOn:null], valid + [paidOn:'2027-01-01']].every { expense(post(path, id), owner, it).status == 400 }
        expense(post(path, id), owner, valid).status == 201
    }

    def 'registra pagamento de outro morador e audita somente a reversão efetiva'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def visitor = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def payer = join(owner, id, resident, 'RESIDENT')
        join(owner, id, visitor, 'VISITOR')
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()
        def path = '/api/v1/houses/{id}/finance/expenses'
        def created = expense(post(path, id), owner, [description: 'Energia', category: 'Moradia',
            kind:'VARIABLE', amountMinor: 16820, shared: false, responsibleId: ownerId, dueOn: '2000-01-01'])
        def expenseId = body(created).get('id').asText()
        def payment = path + '/{expense}/payment'
        def date = [paidOn: '2000-01-03']

        when:
        def paid = expense(put(payment, id, expenseId), resident, date)

        then:
        body(created).get('dueStatus').asText() == 'OVERDUE'
        paid.status == 200
        body(paid).get('dueStatus').asText() == 'PAID'
        body(paid).get('paymentStatus').asText() == 'PAID'
        body(paid).get('paidOn').asText() == '2000-01-03'
        body(paid).get('responsibleId').asText() == ownerId
        body(expense(put(payment, id, expenseId), resident, date)) == body(paid)
        expense(put(payment, id, expenseId), resident, [paidOn: '2000-01-04']).status == 409
        expense(put(payment, id, expenseId), resident, [:]).status == 400
        expense(put(payment, id, expenseId), resident, [paidOn: '2000-02-31']).status == 400
        expense(put(payment, id, expenseId), visitor, date).status == 403
        expense(put(payment, other, expenseId), resident, date).status == 404
        request(delete(payment, id, expenseId).with(csrf().asHeader()), visitor).status == 403
        request(get(path, id), resident).getHeader('X-House-Time-Zone') == 'America/Fortaleza'

        when:
        def reverted = request(delete(payment, id, expenseId).with(csrf().asHeader()), resident)
        def repeated = request(delete(payment, id, expenseId).with(csrf().asHeader()), owner)

        then:
        reverted.status == 200
        body(reverted).get('paymentStatus').asText() == 'PENDING'
        body(reverted).get('dueStatus').asText() == 'OVERDUE'
        !body(reverted).has('paidOn')
        body(repeated) == body(reverted)
        jdbc.sql("SELECT actor_id FROM finance_expense_audit WHERE expense_id = :id AND action = 'PAYMENT_REVERSED'")
            .param('id', UUID.fromString(expenseId)).query(UUID).list()*.toString() == [payer]
    }

    def 'resume somente o mês da casa e rateia cada despesa por sobras em centavos'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def third = account('terceiro')
        def visitor = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()
        def residentId = join(owner, id, resident, 'RESIDENT')
        def thirdId = join(owner, id, third, 'RESIDENT')
        join(owner, id, visitor, 'VISITOR')
        def expenses = '/api/v1/houses/{id}/finance/expenses'
        def summary = '/api/v1/houses/{id}/finance/summary'
        def base = [description: 'Conta', category: 'Moradia', kind: 'FIXED', responsibleId: ownerId,
            shared: true, amountMinor: 100, dueOn: '2027-01-10']
        def paidExpense = body(expense(post(expenses, id), owner, base)).get('id').asText()
        assert expense(post(expenses, id), owner, base + [amountMinor: 1, responsibleId: residentId]).status == 201
        assert expense(post(expenses, id), owner, base + [amountMinor: 20, shared: false, responsibleId: thirdId]).status == 201
        assert expense(post(expenses, id), owner, base + [amountMinor: 99, dueOn: '2027-02-10']).status == 201
        assert expense(post(expenses, id), owner, base.findAll { key, value -> key != 'dueOn' }).status == 201
        assert expense(put(expenses + '/{expense}/payment', id, paidExpense), resident, [paidOn: '2027-02-01']).status == 200
        income(id, ownerId, '2027-01-01', 100000L)
        income(id, thirdId, '2027-01-01', 0L)
        income(other, ownerId, '2027-01-01', 900000L)
        income(id, residentId, '2027-02-01', 888L)

        when:
        def pending = body(request(get(summary, id).param('month', '2027-01'), owner))
        def pendingRows = allocations(pending)

        then:
        pending.get('allocationPendingReason').asText() == 'MISSING_INCOME'
        pending.get('incomeMinor').asLong() == 100000
        pendingRows[residentId].get('incomeMinor').isNull()
        pendingRows[thirdId].get('incomeMinor').asLong() == 0
        pendingRows[thirdId].get('individualOwedMinor').asInt() == 20
        pendingRows[thirdId].get('owedMinor').isNull()
        pendingRows[ownerId].get('sharedOwedMinor').isNull()

        when:
        income(id, residentId, '2027-01-01', 200000L)
        def report = body(request(get(summary, id).param('month', '2027-01'), resident))
        def rows = allocations(report)

        then:
        report.get('allocationStatus').asText() == 'READY'
        !report.has('allocationPendingReason')
        report.get('incomeMinor').asLong() == 300000
        report.get('expensesMinor').asLong() == 121
        report.get('paidMinor').asLong() == 100
        report.get('pendingMinor').asLong() == 21
        report.get('balanceMinor').asLong() == 299879
        rows[ownerId].get('sharedOwedMinor').asInt() == 33
        rows[ownerId].get('responsibleMinor').asInt() == 100
        rows[residentId].get('sharedOwedMinor').asInt() == 68
        rows[residentId].get('responsibleMinor').asInt() == 1
        rows[thirdId].get('sharedOwedMinor').asInt() == 0
        rows[thirdId].get('owedMinor').asInt() == 20
        request(get(summary, id).param('month', '2027-01'), visitor).status == 403
        request(get(summary, id).param('month', '2027-15'), owner).status == 400
        request(get(summary, other).param('month', '2027-01'), resident).status == 404

        when:
        [ownerId, residentId].each { income(id, it, '2027-03-01', 1L) }
        income(id, thirdId, '2027-03-01', 0L)
        assert expense(post(expenses, id), owner, base + [amountMinor: 1, dueOn: '2027-03-10']).status == 201
        def tied = allocations(body(request(get(summary, id).param('month', '2027-03'), owner)))
        [ownerId, residentId, thirdId].each { income(id, it, '2027-04-01', 0L) }
        def zero = body(request(get(summary, id).param('month', '2027-04'), owner))

        then:
        tied[[ownerId, residentId].min()].get('sharedOwedMinor').asInt() == 1
        tied[[ownerId, residentId].max()].get('sharedOwedMinor').asInt() == 0
        zero.get('allocationPendingReason').asText() == 'ZERO_TOTAL_INCOME'
    }

    def 'registra e corrige apenas a própria renda da casa e do mês selecionado'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def visitor = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def ownerId = body(request(get('/api/v1/session'), owner)).get('userId').asText()
        def residentId = join(owner, id, resident, 'RESIDENT')
        def visitorId = join(owner, id, visitor, 'VISITOR')
        def path = '/api/v1/houses/{id}/finance/incomes/{month}/{user}'
        def summary = '/api/v1/houses/{id}/finance/summary'
        def expenses = '/api/v1/houses/{id}/finance/expenses'
        ['2027-01-10','2027-02-10'].each { due ->
            assert expense(post(expenses, id), owner, [description:'Energia', category:'Moradia', kind:'FIXED',
                amountMinor:10000, shared:true, responsibleId:ownerId, dueOn:due]).status == 201
        }

        expect:
        expense(put(path, id, '2027-01', ownerId), owner, [amountMinor:0]).status == 204
        expense(put(path, id, '2027-02', ownerId), owner, [amountMinor:100000]).status == 204
        expense(put(path, id, '2027-01', residentId), resident, [amountMinor:200000]).status == 204
        expense(put(path, id, '2027-02', residentId), resident, [amountMinor:100000]).status == 204
        expense(put(path, id, '2027-01', residentId), owner, [amountMinor:1]).status == 403
        expense(put(path, id, '2027-01', visitorId), visitor, [amountMinor:1]).status == 403
        expense(put(path, other, '2027-01', residentId), resident, [amountMinor:1]).status == 403
        expense(put(path, id, '2027-13', ownerId), owner, [amountMinor:1]).status == 400
        expense(put(path, id, '2027-01', ownerId), owner, [amountMinor:-1]).status == 400
        expense(put(path, id, '2027-01', ownerId), owner, [amountMinor:1.5]).status == 400
        expense(put(path, id, '2027-01', ownerId), owner, [:]).status == 400

        when:
        def january = body(request(get(summary, id).param('month', '2027-01'), owner))
        def february = body(request(get(summary, id).param('month', '2027-02'), owner))
        def update = expense(put(path, id, '2027-01', ownerId), owner, [amountMinor:100000])
        def updated = body(request(get(summary, id).param('month', '2027-01'), resident))

        then:
        update.status == 204
        allocations(january)[ownerId].get('sharedOwedMinor').asInt() == 0
        allocations(updated)[ownerId].get('sharedOwedMinor').asInt() == 3333
        allocations(updated)[residentId].get('incomeMinor').asLong() == 200000
        allocations(february)[ownerId].get('sharedOwedMinor').asInt() == 5000
        body(request(get(summary, id).param('month', '2027-02'), owner)) == february
        expense(put(path, id, '2027-01', ownerId), owner, [amountMinor:100000]).status == 204
        jdbc.sql("SELECT count(*) FROM finance_income WHERE house_id = :id AND user_id = :user AND month_start = DATE '2027-01-01'")
            .param('id', UUID.fromString(id)).param('user', UUID.fromString(ownerId)).query(Long).single() == 1
    }

    private void income(String house, String user, String month, long amount) {
        jdbc.sql("""
            INSERT INTO finance_income (house_id, user_id, month_start, amount_minor)
            VALUES (:house, :user, :month, :amount)
            """).param('house', UUID.fromString(house)).param('user', UUID.fromString(user))
            .param('month', java.time.LocalDate.parse(month)).param('amount', amount).update()
    }

    private static Map allocations(report) {
        report.get('allocations').collectEntries { [it.get('userId').asText(), it] }
    }

    private def expense(builder, String actor, Map data) {
        request(builder.with(csrf().asHeader()).contentType('application/json').content(JSON.writeValueAsString(data)), actor)
    }

    def 'altera os dados e responsáveis da tarefa sem duplicar ou perder a versão confirmada'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def residentId = join(owner, id, resident, 'RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def taskId = body(task(owner, id, [title: 'Fogão', room: 'Cozinha', description: 'Grade',
            repeatEveryDays: 7, dueOn: '2027-01-06'])).get('id').asText()

        when:
        def updated = editTask(resident, id, taskId, '"1"', [title: 'Lavar banheiros', room: null,
            description: null, repeatEveryDays: 5, dueOn: '2027-01-09', assigneeIds: [residentId]])

        then:
        updated.status == 200
        updated.getHeader('ETag') == '"2"'
        body(updated).get('id').asText() == taskId
        body(updated).get('title').asText() == 'Lavar banheiros'
        body(updated).get('assigneeIds').get(0).asText() == residentId
        body(updated).get('repeatEveryDays').asInt() == 5
        body(updated).get('nextDueOn').asText() == '2027-01-09'
        !body(updated).has('room')
        !body(updated).has('description')
        editTask(owner, id, taskId, null, [title: 'Sem versão']).status == 428
        editTask(owner, id, taskId, '"1"', [title: 'Antiga']).status == 412
        editTask(owner, id, taskId, '"2"', [title: ' ']).status == 400
        editTask(owner, id, taskId, '"2"', [repeatEveryDays: 0]).status == 400
        editTask(owner, id, taskId, '"2"', [assigneeIds: [UUID.randomUUID().toString()]]).status == 400
        editTask(guest, id, taskId, '"2"', [title: 'Sem permissão']).status == 403
        editTask(owner, other, taskId, '"2"', [title: 'Outra casa']).status == 404
        body(request(get('/api/v1/houses/{id}/tasks', id), owner)).get(0) == body(updated)

        when:
        def cleared = editTask(owner, id, taskId, '"2"', [repeatEveryDays: null, dueOn: null, assigneeIds: []])

        then:
        cleared.status == 200
        !body(cleared).has('repeatEveryDays')
        !body(cleared).has('nextDueOn')
        body(request(get('/api/v1/houses/{id}/tasks', id).param('scope', 'UNASSIGNED'), owner)).size() == 1
    }

    private def editTask(String actor, String houseId, String taskId, String etag, Map data) {
        def builder = patch('/api/v1/houses/{id}/tasks/{task}', houseId, taskId).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString(data))
        if (etag != null) builder.header('If-Match', etag)
        request(builder, actor)
    }

    def 'exclui tarefas abertas e concluídas apenas na casa correta e com versão vigente'() {
        given:
        def owner = account('criador')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/tasks'
        def open = body(task(owner, id, [title: 'Pendência'])).get('id').asText()
        def done = body(task(owner, id, [title: 'Realizada'])).get('id').asText()
        assert task(owner, other, [title: 'Outra casa']).status == 201
        assert completeTask(owner, id, done, 'done', '2027-01-05').status == 201

        expect:
        body(request(get(path, id).param('status', 'COMPLETED'), owner)).get(0).get('id').asText() == done
        body(request(get(path, id).param('status', 'ALL'), owner)).size() == 2
        removeTask(guest, id, open, '"1"').status == 403
        removeTask(owner, other, open, '"1"').status == 404
        removeTask(owner, id, done, '"1"').status == 412
        removeTask(owner, id, done, null).status == 428
        removeTask(owner, id, done, '"2"').status == 204
        removeTask(owner, id, done, '"2"').status == 404
        body(request(get(path, id).param('status', 'COMPLETED'), owner)).isEmpty()
        body(request(get(path, id).param('status', 'ALL'), owner)).size() == 1
        removeTask(owner, id, open, '"1"').status == 204
        body(request(get(path, id).param('status', 'ALL'), owner)).isEmpty()
        body(request(get(path, other), owner)).size() == 1
    }

    private def removeTask(String actor, String houseId, String taskId, String etag) {
        def builder = delete('/api/v1/houses/{id}/tasks/{task}', houseId, taskId).with(csrf().asHeader())
        if (etag != null) builder.header('If-Match', etag)
        request(builder, actor)
    }

    def 'registra manutenção aberta, valida vínculos e preserva a ocorrência ao remover o responsável'() {
        given:
        def owner = account('criador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def childId = join(owner, id, child, 'CHILD_RESIDENT')
        def guestId = join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/maintenance-cases'

        when:
        def minimal = maintenance(child, id, [title: '  Verificar vazamento  '])
        def detail = maintenance(owner, id, [title: 'Pia', description: 'Gotejamento', location: 'Banheiro',
                responsibleId: childId, plannedOn: '2027-01-11'])
        def first = body(minimal)
        def full = body(detail)

        then:
        minimal.status == 201
        detail.status == 201
        first.title.asText() == 'Verificar vazamento'
        first.status.asText() == 'OPEN'
        first.createdAt.asText()
        !first.has('responsibleId')
        full.status.asText() == 'OPEN'
        full.description.asText() == 'Gotejamento'
        full.location.asText() == 'Banheiro'
        full.responsibleId.asText() == childId
        full.plannedOn.asText() == '2027-01-11'
        body(request(get(path, id), guest)).size() == 2
        request(get(path, other), guest).status == 404
        body(request(get(path, other), owner)).size() == 0
        maintenance(guest, id, [title: 'Bloqueada']).status == 403
        maintenance(child, other, [title: 'Outra casa']).status == 404
        maintenance(owner, id, [title: '  ']).status == 400
        maintenance(owner, id, [title: 'Data inválida', plannedOn: '2027-02-30']).status == 400
        maintenance(owner, id, [title: 'Visitante', responsibleId: guestId]).status == 400
        maintenance(owner, id, [title: 'Sem vínculo', responsibleId: UUID.randomUUID().toString()]).status == 400
        jdbc.sql('SELECT count(*) FROM maintenance_outbox WHERE case_id = :id')
                .param('id', UUID.fromString(full.id.asText())).query(Long).single() == 1

        when:
        def removed = remove(owner, id, childId)
        def remaining = body(request(get(path, id), guest))

        then:
        removed.status == 204
        remaining.size() == 2
        !remaining.find { it.id.asText() == full.id.asText() }.has('responsibleId')
    }

    def 'consulta estados de manutenção inclusive concluída para os quatro papéis vinculados'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        join(owner, id, resident, 'RESIDENT')
        join(owner, id, child, 'CHILD_RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/maintenance-cases'
        def closed = body(maintenance(owner, id, [title: 'Torneira', location: 'Cozinha']))
        def underway = body(maintenance(owner, id, [title: 'Lâmpada']))
        jdbc.sql("UPDATE maintenance_case SET status = 'COMPLETED' WHERE id = :id")
                .param('id', UUID.fromString(closed.id.asText())).update()
        jdbc.sql("UPDATE maintenance_case SET status = 'IN_PROGRESS' WHERE id = :id")
                .param('id', UUID.fromString(underway.id.asText())).update()

        expect:
        [owner, resident, child, guest].every { actor ->
            def response = request(get(path, id), actor)
            def items = body(response)
            response.status == 200 && items.size() == 2 &&
                    items.any { it.id == closed.id && it.status.asText() == 'COMPLETED' && it.location.asText() == 'Cozinha' } &&
                    items.any { it.id == underway.id && it.status.asText() == 'IN_PROGRESS' }
        }
        body(request(get(path, other), owner)).size() == 0
        request(get(path, other), guest).status == 404
    }

    def 'edita e avança manutenção na ordem permitida apenas para adultos vinculados'() {
        given:
        def owner = account('criador')
        def adult = account('morador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        join(owner, id, adult, 'RESIDENT')
        join(owner, id, child, 'CHILD_RESIDENT')
        def guestId = join(owner, id, guest, 'VISITOR')
        def original = body(maintenance(owner, id, [title: 'Lâmpada', description: 'Trocar', location: 'Corredor']))
        def caseId = original.id.asText()

        expect:
        patchMaintenance(child, id, caseId, [status: 'IN_PROGRESS']).status == 403
        patchMaintenance(guest, id, caseId, [location: 'Sala']).status == 403
        patchMaintenance(owner, other, caseId, [title: 'Outra casa']).status == 404
        patchMaintenance(owner, id, caseId, [:]).status == 400
        patchMaintenance(owner, id, caseId, [title: null]).status == 400
        patchMaintenance(owner, id, caseId, [status: 'UNKNOWN']).status == 400
        patchMaintenance(owner, id, caseId, [responsibleId: guestId]).status == 400
        patchMaintenance(owner, id, caseId, [status: 'COMPLETED', title: 'Descartar']).status == 409

        when:
        def start = patchMaintenance(adult, id, caseId, [status: 'IN_PROGRESS', description: null])
        def progress = body(start)

        then:
        start.status == 200
        progress.status.asText() == 'IN_PROGRESS'
        progress.title == original.title
        progress.location == original.location
        progress.createdAt == original.createdAt
        !progress.has('description')
        patchMaintenance(owner, id, caseId, [status: 'OPEN']).status == 409
        patchMaintenance(owner, id, caseId, [status: 'IN_PROGRESS']).status == 409

        when:
        def finish = patchMaintenance(owner, id, caseId, [status: 'COMPLETED', location: 'Sala'])
        def completed = body(finish)
        def list = body(request(get('/api/v1/houses/{id}/maintenance-cases', id), guest))

        then:
        finish.status == 200
        completed.status.asText() == 'COMPLETED'
        completed.location.asText() == 'Sala'
        list.size() == 1
        list.get(0) == completed
        patchMaintenance(adult, id, caseId, [status: 'IN_PROGRESS']).status == 409
        jdbc.sql("SELECT count(*) FROM maintenance_outbox WHERE case_id = :id AND event_type = 'maintenance.case.updated'")
                .param('id', UUID.fromString(caseId)).query(Long).single() == 2
    }

    private def patchMaintenance(String actor, String houseId, String id, Map data) {
        request(patch('/api/v1/houses/{id}/maintenance-cases/{caseId}', houseId, id).with(csrf().asHeader())
                .contentType('application/json').content(JSON.writeValueAsString(data)), actor)
    }

    private def maintenance(String actor, String houseId, Map data) {
        request(post('/api/v1/houses/{id}/maintenance-cases', houseId).with(csrf().asHeader())
                .contentType('application/json').content(JSON.writeValueAsString(data)), actor)
    }

    def 'agenda respeita a semana no fuso da casa, privacidade e controle pelo criador'() {
        given:
        def owner = account('criador')
        def adult = account('morador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def residentId = join(owner, id, adult, 'RESIDENT')
        join(owner, id, child, 'CHILD_RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/calendar/events'
        def data = [title: 'Encontro privado', startsAt: '2026-12-07T01:00:00Z', endsAt: '2026-12-07T03:00:00Z']
        def personal = calendar(post(path, id), owner, data)
        def shared = calendar(post(path, id), adult, data + [title: 'Encontro da casa', visibility: 'HOUSEHOLD',
                participantIds: [residentId], kind: 'Reunião'])
        def personalId = body(personal).id.asText()
        def sharedId = body(shared).id.asText()
        def detail = path + '/{eventId}'

        expect:
        personal.status == 201
        shared.status == 201
        body(personal).visibility.asText() == 'PERSONAL'
        body(shared).participantIds.get(0).asText() == residentId
        request(get(path, id).param('weekStart', '2026-11-30'), guest).getHeader('X-House-Time-Zone') == 'America/Fortaleza'
        [adult, child, guest].every { actor ->
            def visible = body(request(get(path, id).param('weekStart', '2026-11-30'), actor))
            visible.size() == 1 && visible.get(0).id.asText() == sharedId
        }
        body(request(get(path, id).param('weekStart', '2026-11-30'), owner)).size() == 2
        body(request(get(path, id).param('weekStart', '2026-12-07'), owner)).size() == 0
        body(request(get(path, other).param('weekStart', '2026-11-30'), owner)).size() == 0
        request(get(path, other).param('weekStart', '2026-11-30'), guest).status == 404
        request(get(path, id).param('weekStart', '2026-12-01'), owner).status == 400
        calendar(post(path, id), child, data).status == 403
        calendar(post(path, id), guest, data).status == 403
        calendar(post(path, id), owner, data + [endsAt: data.startsAt]).status == 400
        calendar(post(path, id), owner, data + [startsAt: '2026-12-07T01:00:00']).status == 400
        calendar(post(path, id), owner, data + [participantIds: [UUID.randomUUID().toString()]]).status == 400
        calendar(post(path, id), owner, data + [participantIds: [residentId, residentId]]).status == 400
        calendar(patch(detail, id, personalId), adult, [title: 'Não permitido']).status == 404
        calendar(patch(detail, id, sharedId), owner, [title: 'Não permitido']).status == 403
        request(delete(detail, id, sharedId).with(csrf().asHeader()), owner).status == 403
        calendar(patch(detail, id, sharedId), adult, [endsAt: data.startsAt, title: 'Descartar']).status == 400
        body(request(get(path, id).param('weekStart', '2026-11-30'), guest)).get(0).title.asText() == 'Encontro da casa'

        when:
        def edited = calendar(patch(detail, id, sharedId), adult, [visibility: 'PERSONAL', title: 'Agenda pessoal'])
        def allDay = calendar(patch(detail, id, personalId), owner, [allDay: true, startsOn: '2026-12-06', endsOnExclusive: '2026-12-08'])

        then:
        edited.status == 200
        allDay.status == 200
        body(allDay).allDay.asBoolean()
        !body(allDay).has('startsAt')
        body(request(get(path, id).param('weekStart', '2026-12-07'), owner)).get(0).id.asText() == personalId
        body(request(get(path, id).param('weekStart', '2026-11-30'), guest)).size() == 0
        request(delete(detail, id, sharedId).with(csrf().asHeader()), adult).status == 204
        body(request(get(path, id).param('weekStart', '2026-11-30'), adult)).size() == 0
    }

    def 'gera repetições no fuso da casa e cancela somente a ocorrência escolhida'() {
        given:
        def owner = account('criador')
        def adult = account('morador')
        def guest = account('visitante')
        def id = house(owner)
        join(owner, id, adult, 'RESIDENT')
        join(owner, id, guest, 'VISITOR')
        jdbc.sql("UPDATE house SET time_zone = 'America/New_York' WHERE id = :id")
                .param('id', UUID.fromString(id)).update()
        def path = '/api/v1/houses/{id}/calendar/events'
        def weekly = [title: 'Reunião semanal', visibility: 'HOUSEHOLD',
                startsAt: '2027-03-07T15:00:00Z', endsAt: '2027-03-07T16:00:00Z',
                recurrence: [frequency: 'WEEKLY', until: '2027-03-21']]

        when:
        def created = calendar(post(path, id), owner, weekly)
        def firstId = body(created).id.asText()
        def next = body(request(get(path, id).param('weekStart', '2027-03-08'), guest)).get(0)
        def nextId = next.id.asText()
        def selected = path + '/{eventId}'

        then:
        created.status == 201
        body(created).status.asText() == 'SCHEDULED'
        body(created).recurrenceFrequency.asText() == 'WEEKLY'
        nextId != firstId
        java.time.OffsetDateTime.parse(next.startsAt.asText()).toInstant().toString() == '2027-03-14T14:00:00Z'
        calendar(patch(selected, id, nextId), adult, [status: 'CANCELLED']).status == 403
        calendar(patch(selected, id, nextId), owner, [status: 'SCHEDULED']).status == 400
        calendar(post(path, id), owner, weekly + [recurrence: [frequency: 'DAILY', until: '2029-03-07']]).status == 400
        calendar(post(path, id), owner, weekly + [recurrence: [frequency: 'WEEKLY', until: '2027-03-08']]).status == 400

        when:
        def cancelled = calendar(patch(selected, id, nextId), owner, [status: 'CANCELLED'])
        def repeated = calendar(patch(selected, id, nextId), owner, [status: 'CANCELLED'])

        then:
        cancelled.status == 200
        body(cancelled).status.asText() == 'CANCELLED'
        body(repeated) == body(cancelled)
        body(request(get(path, id).param('weekStart', '2027-03-08'), guest)).get(0) == body(cancelled)
        body(request(get(path, id).param('weekStart', '2027-03-15'), guest)).get(0).status.asText() == 'SCHEDULED'
        body(request(get(path, id).param('weekStart', '2027-03-22'), guest)).size() == 0

        when:
        def monthly = calendar(post(path, id), owner, [title: 'Mensal', startsAt: '2027-01-31T15:00:00Z',
                endsAt: '2027-01-31T16:00:00Z', recurrence: [frequency: 'MONTHLY', until: '2027-03-31']])
        def february = body(request(get(path, id).param('weekStart', '2027-02-22'), owner)).get(0)
        def march = body(request(get(path, id).param('weekStart', '2027-03-29'), owner)).get(0)
        def privateId = body(monthly).id.asText()

        then:
        monthly.status == 201
        february.startsAt.asText().startsWith('2027-02-28')
        march.startsAt.asText().startsWith('2027-03-31')
        calendar(patch(selected, id, privateId), owner, [status: 'CANCELLED']).status == 200
        body(request(get(path, id).param('weekStart', '2027-01-25'), guest)).size() == 0
    }

    def 'prévia iCalendar não grava e a confirmação seletiva preserva datas e evita duplicatas'() {
        given:
        def owner = account('criador')
        def guest = account('visitante')
        def id = house(owner)
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/calendar/imports/previews'
        def events = '/api/v1/houses/{id}/calendar/events'
        def session = new org.springframework.mock.web.MockHttpSession()
        def content = ['BEGIN:VCALENDAR', 'VERSION:2.0', 'BEGIN:VEVENT', 'UID:test-1',
            'SUMMARY:Encontro', 'DTSTART;TZID=America/Fortaleza:20261205T100000',
            'DTEND;TZID=America/Fortaleza:20261205T110000', 'END:VEVENT',
            'BEGIN:VEVENT', 'UID:test-2', 'SUMMARY:Feriado', 'DTSTART;VALUE=DATE:20261206',
            'END:VEVENT', 'BEGIN:VEVENT', 'UID:test-3', 'SUMMARY:Fora da semana',
            'DTSTART;VALUE=DATE:20261207', 'END:VEVENT', 'BEGIN:VEVENT', 'UID:invalid', 'DTSTART;VALUE=DATE:wrong', 'END:VEVENT', 'END:VCALENDAR'].join('\r\n')
        def file = new org.springframework.mock.web.MockMultipartFile('file','agenda.ics','text/calendar',
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8))

        when:
        def previewResult = request(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart(path, id)
                .file(file).param('weekStart','2026-11-30').session(session).with(csrf().asHeader()), owner)
        def preview = body(previewResult)
        def selected = preview.candidates.get(1).id.asText()
        def confirmation = path + '/{preview}/confirm'
        def previewId = preview.id.asText()

        then:
        previewResult.status == 201
        preview.source.asText() == 'ICAL'
        preview.skipped.asInt() == 1
        preview.candidates.size() == 2
        preview.candidates.get(1).endsOnExclusive.asText() == '2026-12-07'
        body(request(get(events, id).param('weekStart','2026-11-30'), owner)).size() == 0
        calendar(post(confirmation, id, previewId).session(session), guest, [selected: [[candidateId: selected]]]).status == 403
        calendar(post(confirmation, id, previewId), owner, [selected: [[candidateId: selected]]]).status == 404
        calendar(post(confirmation, id, previewId).session(session), owner, [selected: [[candidateId: UUID.randomUUID()]]]).status == 400

        when:
        def result = calendar(post(confirmation, id, previewId).session(session), owner, [selected: [[candidateId: selected]]])
        def retry = calendar(post(confirmation, id, previewId).session(session), owner,
                [selected: [[candidateId: selected, visibility: 'HOUSEHOLD']]])

        then:
        result.status == 200
        body(result).imported.size() == 1
        body(result).imported.get(0).source.asText() == 'ICAL'
        body(result).imported.get(0).visibility.asText() == 'PERSONAL'
        body(result).imported.get(0).allDay.asBoolean()
        retry.status == 200
        body(retry).alreadyImportedCandidateIds.get(0).asText() == selected
        body(request(get(events, id).param('weekStart','2026-11-30'), owner)).size() == 1
        body(request(get(events, id).param('weekStart','2026-11-30'), guest)).size() == 0
    }

    def 'mantém um plano por posição, compartilha a consulta e permite deixar a refeição em aberto'() {
        given:
        def owner = account('criador')
        def resident = account('morador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        join(owner, id, resident, 'RESIDENT')
        join(owner, id, child, 'CHILD_RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def path = '/api/v1/houses/{id}/meal-plan'
        def slot = path + '/{date}/{type}'
        def day = '2026-12-04'

        expect:
        body(request(get(path, id).param('weekStart', '2026-11-30'), guest)).isEmpty()
        calendar(put(slot, id, day, 'LUNCH'), child, [description: 'Teste']).status == 403
        calendar(put(slot, id, day, 'LUNCH'), guest, [description: 'Teste']).status == 403
        request(get(path, other).param('weekStart', '2026-11-30'), guest).status == 404
        request(get(path, id).param('weekStart', '2026-12-01'), owner).status == 400
        calendar(put(slot, id, day, 'BRUNCH'), owner, [description: 'Teste']).status == 400
        calendar(put(slot, id, '2026-02-30', 'LUNCH'), owner, [description: 'Teste']).status == 400
        calendar(put(slot, id, day, 'LUNCH'), owner, [:]).status == 400
        calendar(put(slot, id, day, 'LUNCH'), owner, [description: 22]).status == 400

        when:
        def first = calendar(put(slot, id, day, 'LUNCH'), owner, [description: '  Arroz e feijão  '])
        def repeated = calendar(put(slot, id, day, 'LUNCH'), owner, [description: 'Arroz e feijão'])
        def following = calendar(put(slot, id, '2026-12-07', 'DINNER'), resident, [description: 'Sopa'])

        then:
        first.status == 200
        body(first).description.asText() == 'Arroz e feijão'
        body(repeated) == body(first)
        following.status == 200
        [resident, child, guest].every { actor ->
            def result = request(get(path, id).param('weekStart', '2026-11-30'), actor)
            body(result).size() == 1 && body(result).get(0) == body(first)
        }
        body(request(get(path, id).param('weekStart', '2026-12-07'), owner)).get(0) == body(following)
        body(request(get(path, other).param('weekStart', '2026-11-30'), owner)).isEmpty()

        when:
        def cleared = calendar(put(slot, id, day, 'LUNCH'), resident, [description: null])
        def week = request(get(path, id).param('weekStart', '2026-11-30'), guest)

        then:
        cleared.status == 200
        body(cleared).path('description').isNull()
        body(week).size() == 1
        body(week).get(0) == body(cleared)
        week.getHeader('X-House-Time-Zone') == 'America/Fortaleza'
        jdbc.sql('SELECT count(*) FROM shopping_item WHERE house_id = :id')
                .param('id', UUID.fromString(id)).query(Long).single() == 0
    }

    def 'painel conta pendências atuais por casa e omite o financeiro de papéis ou casas sem acesso'() {
        given:
        def owner = account('criador')
        def adult = account('morador')
        def child = account('crianca')
        def guest = account('visitante')
        def id = house(owner)
        def other = house(owner)
        def adultId = join(owner, id, adult, 'RESIDENT')
        join(owner, id, child, 'CHILD_RESIDENT')
        join(owner, id, guest, 'VISITOR')
        def endpoint = '/api/v1/houses/{id}/dashboard'
        def expenses = '/api/v1/houses/{id}/finance/expenses'
        def before = body(request(get(endpoint, id), owner))

        when:
        def pending = shopping(owner, id, '{"name":"Arroz","recurring":false}')
        def repeated = shopping(owner, id, '{"name":"Sabão","recurring":true,"replenishmentDays":7}')
        def purchased = shopping(owner, id, '{"name":"Feijão","recurring":false}')
        jdbc.sql("UPDATE shopping_item SET status = 'PURCHASED', last_purchased_at = now() - interval '8 days', replenishes_at = now() - interval '1 hour' WHERE id = :id")
                .param('id', UUID.fromString(body(repeated).id.asText())).update()
        jdbc.sql("UPDATE shopping_item SET status = 'PURCHASED' WHERE id = :id")
                .param('id', UUID.fromString(body(purchased).id.asText())).update()
        def unassigned = task(owner, id, [title: 'Varrer'])
        def delegated = task(owner, id, [title: 'Organizar', assigneeIds: [adultId]])
        def completed = task(owner, id, [title: 'Concluída'])
        jdbc.sql("UPDATE house_task SET status = 'COMPLETED' WHERE id = :id")
                .param('id', UUID.fromString(body(completed).id.asText())).update()
        def base = [description: 'Conta', amountMinor: 100, kind: 'FIXED', category: 'Casa', responsibleId: adultId, shared: true]
        def withoutDue = expense(post(expenses, id), owner, base)
        def overdue = expense(post(expenses, id), owner, base + [dueOn: '2000-01-01'])
        def paid = expense(post(expenses, id), owner, base + [dueOn: '2000-01-01'])
        jdbc.sql("UPDATE finance_expense SET paid_on = DATE '2000-01-01' WHERE id = :id")
                .param('id', UUID.fromString(body(paid).id.asText())).update()
        def counts = body(request(get(endpoint, id), adult))

        then:
        before.shoppingPending.asInt(-1) == 0
        before.financialOverdue.asInt(-1) == 0
        [pending, repeated, purchased, unassigned, delegated, completed, withoutDue, overdue, paid].every { it.status == 201 }
        counts.shoppingPending.asInt() == 2
        counts.tasksOpen.asInt() == 2
        counts.financialPending.asInt() == 2
        counts.financialOverdue.asInt() == 1
        [child, guest].every { actor ->
            def result = body(request(get(endpoint, id), actor))
            result.tasksOpen.asInt() == 2 && !result.has('financialPending') && !result.has('financialOverdue')
        }
        request(get(endpoint, other), guest).status == 404
        body(request(get(endpoint, other), owner)).tasksOpen.asInt(-1) == 0

        when:
        jdbc.sql('UPDATE house SET finance_enabled = false WHERE id = :id').param('id', UUID.fromString(id)).update()
        def disabled = body(request(get(endpoint, id), owner))

        then:
        disabled.shoppingPending.asInt() == 2
        !disabled.has('financialPending')
        !disabled.has('financialOverdue')
        !disabled.has('unavailableIndicators')
        request(get(expenses, id), owner).status == 403
    }

    private def calendar(builder, String actor, Map data) {
        request(builder.with(csrf().asHeader()).contentType('application/json').content(JSON.writeValueAsString(data)), actor)
    }

    private String house(String owner) {
        def response = request(post('/api/v1/houses').with(csrf().asHeader()).contentType('application/json')
            .content('{"name":"Casa teste"}'), owner)
        assert response.status == 201
        body(response).get('id').asText()
    }

    private def invite(String owner, String id, String email, String role) {
        request(post('/api/v1/houses/{id}/invitations', id).with(csrf().asHeader()).contentType('application/json')
            .content(JSON.writeValueAsString([recipientEmail: email, role: role])), owner)
    }

    private def request(builder, String email, boolean verified = true) {
        mvc.perform(builder.with(oidcLogin().idToken {
            it.issuer('https://issuer.example').subject(email).claim('email', email)
                .claim('email_verified', verified).claim('name', 'Conta de teste')
        })).andReturn().response
    }

    private static def body(response) {
        JSON.readTree(response.contentAsByteArray)
    }

    private static String account(String role) { role + '+' + UUID.randomUUID() + '@example.test' }
}
