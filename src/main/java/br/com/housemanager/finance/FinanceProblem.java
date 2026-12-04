package br.com.housemanager.finance;

import org.springframework.http.HttpStatus;

final class FinanceProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private FinanceProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static FinanceProblem invalid(String detail) {
        return new FinanceProblem(HttpStatus.BAD_REQUEST, "INVALID_EXPENSE", detail);
    }

    static FinanceProblem unavailable() {
        return new FinanceProblem(HttpStatus.NOT_FOUND, "FINANCE_UNAVAILABLE", "A casa ou despesa está indisponível.");
    }

    static FinanceProblem forbidden() {
        return new FinanceProblem(HttpStatus.FORBIDDEN, "FINANCE_FORBIDDEN", "Seu papel não permite acessar o Financeiro desta casa.");
    }

    static FinanceProblem paymentConflict() {
        return new FinanceProblem(HttpStatus.CONFLICT, "PAYMENT_ALREADY_REGISTERED",
                "A despesa já está paga. Desfaça a marcação para registrar outra data.");
    }

    static FinanceProblem incomeForbidden() {
        return new FinanceProblem(HttpStatus.FORBIDDEN, "INCOME_WRITE_FORBIDDEN",
                "Você só pode editar a própria renda em uma casa onde tem vínculo ativo.");
    }

    static FinanceProblem invalidIncome() {
        return new FinanceProblem(HttpStatus.BAD_REQUEST, "INVALID_INCOME", "Informe a renda em centavos, com valor igual ou maior que zero.");
    }
}