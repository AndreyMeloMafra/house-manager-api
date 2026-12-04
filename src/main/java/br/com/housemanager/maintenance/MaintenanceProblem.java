package br.com.housemanager.maintenance;

import org.springframework.http.HttpStatus;

final class MaintenanceProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private MaintenanceProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static MaintenanceProblem invalid(String detail) {
        return new MaintenanceProblem(HttpStatus.BAD_REQUEST, "INVALID_MAINTENANCE", detail);
    }

    static MaintenanceProblem unavailable() {
        return new MaintenanceProblem(HttpStatus.NOT_FOUND, "MAINTENANCE_UNAVAILABLE", "A casa está indisponível.");
    }

    static MaintenanceProblem invalidTransition() {
        return new MaintenanceProblem(HttpStatus.CONFLICT, "INVALID_MAINTENANCE_TRANSITION",
                "A manutenção deve avançar de Aberta para Em andamento e depois para Concluída.");
    }

    static MaintenanceProblem forbidden() {
        return new MaintenanceProblem(HttpStatus.FORBIDDEN, "MAINTENANCE_WRITE_FORBIDDEN",
                "Seu papel não permite alterar manutenções nesta casa.");
    }
}
