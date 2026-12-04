package br.com.housemanager.house;

import org.springframework.http.HttpStatus;

final class HouseProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private HouseProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static HouseProblem invalid(String detail) {
        return new HouseProblem(HttpStatus.BAD_REQUEST, "INVALID_HOUSE_INPUT", detail);
    }

    static HouseProblem duplicateAddress() {
        return new HouseProblem(HttpStatus.CONFLICT, "DUPLICATE_HOUSE_ADDRESS",
                "Já existe uma casa acessível com esse endereço.");
    }
}
