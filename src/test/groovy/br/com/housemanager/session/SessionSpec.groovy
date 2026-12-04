package br.com.housemanager.session

import br.com.housemanager.HouseManagerApplication
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.test.context.bean.override.convention.TestBean
import org.springframework.test.web.servlet.MockMvc
import spock.lang.Specification
import tools.jackson.databind.json.JsonMapper

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post

@SpringBootTest(classes = HouseManagerApplication, properties = [
    'spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration',
    'spring.flyway.enabled=false',
    'app.web.enabled=true',
    'app.houses.outbox-enabled=false',
    'app.shopping.scheduler-enabled=false',
    'app.maintenance.outbox-enabled=false'
])
@AutoConfigureMockMvc
class SessionSpec extends Specification {
    @Autowired MockMvc mvc
    static final UUID USER_ID = UUID.fromString('3e0a6c03-877f-4694-9359-0c3bca649e07')

    @TestBean(name = 'clientRegistrationRepository', methodName = 'stubRegistrations')
    ClientRegistrationRepository registrations

    @TestBean(methodName = 'stubIdentities')
    UserIdentityRepository userIdentityRepository

    @TestBean(methodName = 'stubJdbc')
    JdbcClient jdbcClient

    static JdbcClient stubJdbc() {
        return { sql -> throw new AssertionError('A sessão não deve consultar diretamente o banco') } as JdbcClient
    }

    static ClientRegistrationRepository stubRegistrations() {
        return { registrationId -> null } as ClientRegistrationRepository
    }

    static UserIdentityRepository stubIdentities() {
        return new UserIdentityRepository(null) {
            @Override
            UUID resolve(OidcUser user) {
                assert user.issuer.toString() == 'https://issuer.example'
                assert user.subject == 'morador'
                return USER_ID
            }
        }
    }

    def 'consulta autenticada entrega identidade e token aceito pelo logout'() {
        when:
        def login = mvc.perform(get('/api/v1/session').with(oidcLogin().idToken {
            it.issuer('https://issuer.example').subject('morador').claim('name', 'Morador de teste')
        })).andReturn()
        def session = login.request.getSession(false) as MockHttpSession
        def body = JsonMapper.builder().build().readTree(login.response.contentAsByteArray)

        then:
        login.response.status == 200
        body.get('userId').asText() == USER_ID.toString()
        body.get('displayName').asText() == 'Morador de teste'
        def token = body.get('csrfToken').asText()
        token

        when:
        def invalid = mvc.perform(post('/api/v1/session/logout').session(session)
            .header('X-CSRF-TOKEN', 'incorreto')).andReturn().response
        def logout = mvc.perform(post('/api/v1/session/logout').session(session)
            .header('X-CSRF-TOKEN', token)).andReturn().response

        then:
        invalid.status == 403
        invalid.contentType.startsWith('application/problem+json')
        logout.status == 204
        session.invalid
    }

    def 'sessao ausente recebe 401 na consulta ou logout'() {
        expect:
        def result = mvc.perform(request).andReturn().response
        result.status == 401
        result.contentType.startsWith('application/problem+json')

        where:
        request << [get('/api/v1/session'), post('/api/v1/session/logout')]
    }

    def 'retorna ao frontend se o callback OIDC chegar sem a sessão de autorização'() {
        when:
        def result = mvc.perform(get('/login/oauth2/code/house-manager')
            .param('code', 'codigo-de-teste').param('state', 'estado-de-teste')).andReturn().response

        then:
        result.status == 302
        result.redirectedUrl == '/?loginError=1'
    }

    def 'usa nome padrao quando o provedor omite o nome'() {
        expect:
        def result = mvc.perform(get('/api/v1/session').with(oidcLogin().idToken {
            it.issuer('https://issuer.example').subject('morador')
        })).andReturn().response
        def body = JsonMapper.builder().build().readTree(result.contentAsByteArray)
        result.status == 200
        body.get('displayName').asText() == 'Usuário'
    }
}
