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

    static HouseProblem unavailable() {
        return new HouseProblem(HttpStatus.NOT_FOUND, "HOUSE_UNAVAILABLE",
                "Esta casa está indisponível ou você perdeu o acesso.");
    }

    static HouseProblem forbidden() {
        return new HouseProblem(HttpStatus.FORBIDDEN, "HOUSE_EDIT_FORBIDDEN", "Você não tem permissão para editar esta casa.");
    }

    static HouseProblem deletionForbidden() {
        return new HouseProblem(HttpStatus.FORBIDDEN, "HOUSE_DELETE_FORBIDDEN", "Somente o morador criador pode excluir esta casa.");
    }

    static HouseProblem versionRequired() {
        return new HouseProblem(HttpStatus.PRECONDITION_REQUIRED, "HOUSE_VERSION_REQUIRED", "Informe a versão da casa.");
    }

    static HouseProblem versionMismatch() {
        return new HouseProblem(HttpStatus.PRECONDITION_FAILED, "HOUSE_VERSION_MISMATCH",
                "A casa foi alterada em outra sessão. Volte e abra os dados atualizados antes de editar novamente.");
    }

    static HouseProblem duplicateAddress() {
        return new HouseProblem(HttpStatus.CONFLICT, "DUPLICATE_HOUSE_ADDRESS",
                "Já existe uma casa acessível com esse endereço.");
    }
}
