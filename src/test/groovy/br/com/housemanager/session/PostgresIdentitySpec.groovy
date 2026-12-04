package br.com.housemanager.session

import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import spock.lang.Shared
import spock.lang.Specification

class PostgresIdentitySpec extends Specification {
    @Shared PostgreSQLContainer postgres = new PostgreSQLContainer('postgres:17-alpine')
    @Shared UserIdentityRepository identities

    def setupSpec() {
        postgres.start()
        def source = new DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        Flyway.configure().dataSource(source).load().migrate()
        identities = new UserIdentityRepository(JdbcClient.create(source))
    }

    def cleanupSpec() {
        postgres.close()
    }

    def 'mantem identificador para o mesmo emissor e subject'() {
        when:
        def id = identities.findOrCreate('https://issuer.example', 'morador')

        then:
        identities.findOrCreate('https://issuer.example', 'morador') == id
        identities.findOrCreate('https://outro-issuer.example', 'morador') != id
        identities.findOrCreate('https://issuer.example', 'outro-morador') != id
    }
}
