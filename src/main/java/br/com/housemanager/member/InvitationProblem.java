package br.com.housemanager.member;

import org.springframework.http.HttpStatus;

final class InvitationProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private InvitationProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static InvitationProblem invalid(String detail) {
        return new InvitationProblem(HttpStatus.BAD_REQUEST, "INVALID_INVITATION", detail);
    }

    static InvitationProblem unavailable() {
        return new InvitationProblem(HttpStatus.NOT_FOUND, "INVITATION_UNAVAILABLE", "O convite ou a casa está indisponível.");
    }

    static InvitationProblem missingMember() {
        return new InvitationProblem(HttpStatus.NOT_FOUND, "MEMBER_UNAVAILABLE", "A pessoa não tem vínculo com esta casa.");
    }

    static InvitationProblem forbidden() {
        return new InvitationProblem(HttpStatus.FORBIDDEN, "INVITATION_FORBIDDEN", "Sua conta não tem permissão para esta ação.");
    }

    static InvitationProblem conflict(String detail) {
        return new InvitationProblem(HttpStatus.CONFLICT, "INVITATION_CONFLICT", detail);
    }

    static InvitationProblem delivery() {
        return new InvitationProblem(HttpStatus.INTERNAL_SERVER_ERROR, "INVITATION_DELIVERY_FAILED",
                "Não foi possível enviar o convite por e-mail. Tente novamente.");
    }
}
