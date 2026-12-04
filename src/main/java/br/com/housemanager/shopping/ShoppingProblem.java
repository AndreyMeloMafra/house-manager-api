package br.com.housemanager.shopping;

import org.springframework.http.HttpStatus;

final class ShoppingProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private ShoppingProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static ShoppingProblem invalid(String detail) {
        return new ShoppingProblem(HttpStatus.BAD_REQUEST, "INVALID_SHOPPING_ITEM", detail);
    }

    static ShoppingProblem unavailable() {
        return new ShoppingProblem(HttpStatus.NOT_FOUND, "SHOPPING_HOUSE_UNAVAILABLE", "A casa está indisponível.");
    }

    static ShoppingProblem forbidden() {
        return new ShoppingProblem(HttpStatus.FORBIDDEN, "SHOPPING_WRITE_FORBIDDEN",
                "Seu papel não permite adicionar itens nesta casa.");
    }
}
