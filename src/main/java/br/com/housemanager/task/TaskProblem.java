package br.com.housemanager.task;

import org.springframework.http.HttpStatus;

final class TaskProblem extends RuntimeException {
    final HttpStatus status;
    final String code;

    private TaskProblem(HttpStatus status, String code, String detail) {
        super(detail);
        this.status = status;
        this.code = code;
    }

    static TaskProblem invalid(String detail) {
        return new TaskProblem(HttpStatus.BAD_REQUEST, "INVALID_TASK", detail);
    }

    static TaskProblem unavailable() {
        return new TaskProblem(HttpStatus.NOT_FOUND, "TASK_HOUSE_UNAVAILABLE", "A casa está indisponível.");
    }

    static TaskProblem forbidden() {
        return new TaskProblem(HttpStatus.FORBIDDEN, "TASK_WRITE_FORBIDDEN", "Seu papel não permite alterar tarefas nesta casa.");
    }

    static TaskProblem missingTask() {
        return new TaskProblem(HttpStatus.NOT_FOUND, "TASK_UNAVAILABLE", "A tarefa está indisponível.");
    }

    static TaskProblem conflict(String detail) {
        return new TaskProblem(HttpStatus.CONFLICT, "TASK_COMPLETION_CONFLICT", detail);
    }

    static TaskProblem versionRequired() {
        return new TaskProblem(HttpStatus.PRECONDITION_REQUIRED, "TASK_VERSION_REQUIRED", "Informe a versão da tarefa.");
    }

    static TaskProblem versionMismatch() {
        return new TaskProblem(HttpStatus.PRECONDITION_FAILED, "TASK_VERSION_MISMATCH",
                "A tarefa mudou em outra sessão. Volte à lista para consultar a versão atual.");
    }
}