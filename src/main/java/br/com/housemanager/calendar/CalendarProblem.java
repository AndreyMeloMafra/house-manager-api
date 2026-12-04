package br.com.housemanager.calendar;

import org.springframework.http.HttpStatus;

final class CalendarProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private CalendarProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static CalendarProblem invalid(String detail) {
        return new CalendarProblem(HttpStatus.BAD_REQUEST, "INVALID_CALENDAR_EVENT", detail);
    }

    static CalendarProblem unavailable() {
        return new CalendarProblem(HttpStatus.NOT_FOUND, "CALENDAR_UNAVAILABLE", "A casa ou o compromisso está indisponível.");
    }

    static CalendarProblem forbidden() {
        return new CalendarProblem(HttpStatus.FORBIDDEN, "CALENDAR_WRITE_FORBIDDEN", "Você só pode alterar seus próprios compromissos como morador adulto.");
    }
}
