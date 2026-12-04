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
import tools.jackson.databind.json.JsonMapper

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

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
