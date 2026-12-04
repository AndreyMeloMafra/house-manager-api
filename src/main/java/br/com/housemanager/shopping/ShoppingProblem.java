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
                "Seu papel não permite alterar itens nesta casa.");
    }

    static ShoppingProblem missingItem() {
        return new ShoppingProblem(HttpStatus.NOT_FOUND, "SHOPPING_ITEM_UNAVAILABLE", "O item está indisponível.");
    }

    static ShoppingProblem versionRequired() {
        return new ShoppingProblem(HttpStatus.PRECONDITION_REQUIRED, "SHOPPING_VERSION_REQUIRED",
                "Informe a versão do item.");
    }

    static ShoppingProblem versionMismatch() {
        return new ShoppingProblem(HttpStatus.PRECONDITION_FAILED, "SHOPPING_VERSION_MISMATCH",
                "O item mudou desde a última leitura. Consulte a versão atual.");
    }
}