package br.com.housemanager.house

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
import spock.util.concurrent.PollingConditions
import tools.jackson.databind.json.JsonMapper

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch

@SpringBootTest(classes = HouseManagerApplication)
@AutoConfigureMockMvc
class HouseSpec extends Specification {
    static final JsonMapper JSON = JsonMapper.builder().build()
    static PostgreSQLContainer postgres

    @Autowired MockMvc mvc
    @Autowired JdbcClient jdbc

    @TestBean(name = 'clientRegistrationRepository', methodName = 'stubRegistrations')
    ClientRegistrationRepository registrations

    static ClientRegistrationRepository stubRegistrations() {
        return { registrationId -> null } as ClientRegistrationRepository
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

    def cleanupSpec() {
        postgres?.close()
    }

    def 'cria com nome, associa o criador e lista somente as casas vinculadas'() {
        given:
        def user = UUID.randomUUID().toString()
        def other = UUID.randomUUID().toString()

        when:
        def created = create(user, [name: ' Casa do Ipê '])
        def house = JSON.readTree(created.contentAsByteArray)
        def list = listFor(user)
        def otherList = listFor(other)
        def membership = jdbc.sql('SELECT role FROM house_membership WHERE house_id = :id')
            .param('id', UUID.fromString(house.get('id').asText())).query(String).single()

        then:
        created.status == 201
        created.getHeader('ETag') == '"1"'
        house.get('name').asText() == 'Casa do Ipê'
        house.get('street').isNull()
        list.size() == 1
        list.get(0).get('id') == house.get('id')
        otherList.isEmpty()
        membership == 'CREATOR_RESIDENT'
    }

    def 'consulta somente com vínculo e deixa de listar após a exclusão'() {
        given:
        def owner = UUID.randomUUID().toString()
        def resident = UUID.randomUUID().toString()
        def created = JSON.readTree(create(owner, [name: 'Casa vinculada', street: 'Rua A']).contentAsByteArray)
        def houseId = created.get('id').asText()
        def before = detail(resident, houseId)
        def memberId = jdbc.sql('SELECT id FROM app_user WHERE subject = :subject')
            .param('subject', resident).query(UUID).single()
        jdbc.sql("""
            INSERT INTO house_membership (house_id, user_id, role, created_by_user_id)
            SELECT id, :member, 'RESIDENT', created_by_user_id FROM house WHERE id = :house
            """).param('member', memberId).param('house', UUID.fromString(houseId)).update()

        when:
        def accessible = detail(resident, houseId)
        def list = listFor(resident)

        then:
        before.status == 404
        accessible.status == 200
        accessible.getHeader('ETag') == '"1"'
        JSON.readTree(accessible.contentAsByteArray) == created
        list.size() == 1

        when:
        jdbc.sql('DELETE FROM house WHERE id = :id').param('id', UUID.fromString(houseId)).update()

        then:
        detail(resident, houseId).status == 404
        listFor(resident).isEmpty()
    }

    private def detail(String user, String houseId) {
        mvc.perform(get('/api/v1/houses/{houseId}', houseId).with(login(user))).andReturn().response
    }

    def 'atualiza campos presentes, limpa complemento e impede escrita com versão antiga'() {
        given:
        def owner = UUID.randomUUID().toString()
        def created = JSON.readTree(create(owner, [name: 'Casa', street: 'Rua A', number: '1', complement: 'Ap 2']).contentAsByteArray)
        def id = created.get('id').asText()

        when:
        def missing = edit(owner, id, null, [name: 'Nova'])
        def updated = edit(owner, id, '"1"', [name: 'Nova', complement: null])
        def stale = edit(owner, id, '"1"', [name: 'Antiga'])
        def house = JSON.readTree(updated.contentAsByteArray)

        then:
        missing.status == 428
        updated.status == 200
        updated.getHeader('ETag') == '"2"'
        house.get('name').asText() == 'Nova'
        house.get('street').asText() == 'Rua A'
        house.get('complement').isNull()
        stale.status == 412
        JSON.readTree(detail(owner, id).contentAsByteArray) == house
    }

    def 'recusa duplicidade e impede que visitante edite'() {
        given:
        def owner = UUID.randomUUID().toString()
        def guest = UUID.randomUUID().toString()
        def id = JSON.readTree(create(owner, [name: 'Casa', street: 'Rua A', number: '1']).contentAsByteArray)
            .get('id').asText()
        create(owner, [name: 'Outra', street: 'Rua B', number: '1'])
        detail(guest, id)
        jdbc.sql("""
            INSERT INTO house_membership (house_id, user_id, role, created_by_user_id)
            SELECT h.id, u.id, 'VISITOR', h.created_by_user_id FROM house h, app_user u
            WHERE h.id = :house AND u.subject = :subject
            """).param('house', UUID.fromString(id)).param('subject', guest).update()

        expect:
        detail(guest, id).getHeader('X-House-Can-Edit') == 'false'
        edit(guest, id, '"1"', [name: 'Visitante']).status == 403
        edit(owner, id, '"1"', [name: ' ']).status == 400
        edit(owner, id, '"1"', [street: 'RÚA B']).status == 409
        detail(owner, id).getHeader('ETag') == '"1"'
    }

    private def edit(String user, String id, String etag, Map data) {
        def request = patch('/api/v1/houses/{houseId}', id).with(login(user)).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString(data))
        if (etag != null) request.header('If-Match', etag)
        mvc.perform(request).andReturn().response
    }

    def 'exclui com o criador, remove vínculos e publica o evento com a audiência capturada'() {
        given:
        def owner = UUID.randomUUID().toString()
        def resident = UUID.randomUUID().toString()
        def id = JSON.readTree(create(owner, [name: 'Casa descartável']).contentAsByteArray).get('id').asText()
        detail(resident, id)
        link(resident, id, 'RESIDENT')
        def memberIds = jdbc.sql('SELECT user_id::text FROM house_membership WHERE house_id = :id')
            .param('id', UUID.fromString(id)).query(String).list() as Set

        when:
        def forbidden = remove(resident, id)
        def permitted = remove(owner, id)
        def copied = jdbc.sql('SELECT unnest(audience) FROM house_deletion_outbox WHERE house_id = :id')
            .param('id', UUID.fromString(id)).query(String).list() as Set

        then:
        forbidden.status == 403
        permitted.status == 204
        copied == memberIds
        listFor(owner).isEmpty()
        listFor(resident).isEmpty()
        detail(resident, id).status == 404
        remove(owner, id).status == 404

        and:
        new PollingConditions(timeout: 5).eventually {
            assert jdbc.sql('SELECT published_at IS NOT NULL FROM house_deletion_outbox WHERE house_id = :id')
                .param('id', UUID.fromString(id)).query(Boolean).single()
        }
    }

    def 'preserva a casa se o evento de exclusão não puder ser gravado'() {
        given:
        def owner = UUID.randomUUID().toString()
        def id = JSON.readTree(create(owner, [name: 'Casa preservada']).contentAsByteArray).get('id').asText()
        jdbc.sql("ALTER TABLE house_deletion_outbox ADD CONSTRAINT reject_deletion_test CHECK (house_id <> '${id}')").update()

        when:
        def response = remove(owner, id)

        then:
        response.status == 500
        detail(owner, id).status == 200
        listFor(owner).size() == 1

        cleanup:
        jdbc.sql('ALTER TABLE house_deletion_outbox DROP CONSTRAINT IF EXISTS reject_deletion_test').update()
    }

    private def remove(String user, String id) {
        mvc.perform(delete('/api/v1/houses/{houseId}', id).with(login(user)).with(csrf().asHeader()))
            .andReturn().response
    }

    private void link(String user, String id, String role) {
        jdbc.sql("""
            INSERT INTO house_membership (house_id, user_id, role, created_by_user_id)
            SELECT h.id, u.id, :role, h.created_by_user_id FROM house h, app_user u
            WHERE h.id = :id AND u.subject = :subject
            """).param('id', UUID.fromString(id)).param('subject', user).param('role', role).update()
    }

    def 'compara a morada no escopo do solicitante e aceita endereços parciais'() {
        given:
        def user = UUID.randomUUID().toString()
        def other = UUID.randomUUID().toString()
        def address = [name: 'Casa', street: 'Rua do Ipê', number: '12a']

        expect:
        create(user, address).status == 201
        create(user, [name: 'Outra', street: ' RÚA  DO IPE ', number: '12A', complement: ' ']).status == 409
        create(user, address + [complement: 'Casa 2']).status == 201
        create(user, [name: 'Parcial', street: 'Rua do Ipê']).status == 201
        create(user, [name: 'Parcial', street: 'Rua do Ipê']).status == 201
        create(other, address).status == 201
        listFor(user).size() == 4
    }

    def 'recusa dados inválidos sem criar casas'() {
        given:
        def user = UUID.randomUUID().toString()

        expect:
        create(user, data).status == 400
        listFor(user).isEmpty()

        where:
        data << [[:], [name: '   '], [name: 'Casa', number: 12], [name: 'Casa', role: 'CREATOR_RESIDENT']]
    }

    def 'protege a consulta e o cadastro sem sessão ou CSRF'() {
        expect:
        mvc.perform(get('/api/v1/houses')).andReturn().response.status == 401
        mvc.perform(post('/api/v1/houses').with(login(UUID.randomUUID().toString()))
            .contentType('application/json').content('{"name":"Casa"}')).andReturn().response.status == 403
    }

    def 'serializa duas criações concorrentes no mesmo endereço'() {
        given:
        def user = UUID.randomUUID().toString()
        def pool = Executors.newFixedThreadPool(2)
        def data = [name: 'Casa', street: 'Rua Concorrente', number: '12']

        when:
        def first = pool.submit({ create(user, data).status } as java.util.concurrent.Callable<Integer>)
        def second = pool.submit({ create(user, data).status } as java.util.concurrent.Callable<Integer>)

        then:
        [first.get(), second.get()].sort() == [201, 409]
        listFor(user).size() == 1

        cleanup:
        pool.shutdownNow()
    }

    def 'desfaz a casa quando a criação do vínculo falha'() {
        given:
        def user = UUID.randomUUID().toString()
        def name = 'Falha de vínculo ' + UUID.randomUUID()
        def internalId = mvc.perform(get('/api/v1/session').with(login(user))).andReturn().response
        def userId = JSON.readTree(internalId.contentAsByteArray).get('userId').asText()
        jdbc.sql("ALTER TABLE house_membership ADD CONSTRAINT house_test_reject_user CHECK (user_id <> '${userId}')").update()

        when:
        def response = create(user, [name: name])
        def count = jdbc.sql('SELECT count(*) FROM house WHERE name = :name').param('name', name)
            .query(Long).single()

        then:
        response.status == 500
        count == 0

        cleanup:
        jdbc.sql('ALTER TABLE house_membership DROP CONSTRAINT IF EXISTS house_test_reject_user').update()
    }

    private def create(String user, Map data) {
        mvc.perform(post('/api/v1/houses').with(login(user)).with(csrf().asHeader())
            .contentType('application/json').content(JSON.writeValueAsString(data))).andReturn().response
    }

    private def listFor(String user) {
        def result = mvc.perform(get('/api/v1/houses').with(login(user))).andReturn().response
        assert result.status == 200
        return JSON.readTree(result.contentAsByteArray)
    }

    private static def login(String user) {
        oidcLogin().idToken { it.issuer('https://issuer.example').subject(user) }
    }
}
