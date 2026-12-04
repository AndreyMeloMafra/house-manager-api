package br.com.housemanager.house

import spock.lang.Specification
import tools.jackson.databind.json.JsonMapper

class HouseInputSpec extends Specification {
    def 'normaliza endereço sem alterar a grafia exibida'() {
        given:
        def body = JsonMapper.builder().build().readTree('{"name":" Casa ","street":"  RÚA   do Ipê ","number":"12A","complement":" "}')
        def input = HouseInput.from(body)

        expect:
        input.name() == 'Casa'
        input.street() == 'RÚA   do Ipê'
        HouseInput.addressKey(input.street()) == 'rua do ipe'
        HouseInput.addressKey(input.number()) == '12a'
        HouseInput.addressKey(input.complement()) == ''
    }
}
