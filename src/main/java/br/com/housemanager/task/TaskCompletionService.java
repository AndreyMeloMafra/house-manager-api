package br.com.housemanager.task;

import java.time.LocalDate;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class TaskCompletionService {
    private final JdbcClient jdbc;
    private final TaskService tasks;
    private final ApplicationEventPublisher events;

    TaskCompletionService(JdbcClient jdbc, TaskService tasks, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.tasks = tasks;
        this.events = events;
    }

    @Transactional
    public Completion complete(OidcUser principal, UUID house, UUID taskId, String key, String ifMatch, JsonNode body) {
        UUID actor = tasks.authorizeWrite(principal, house);
        TaskService.Task task = tasks.find(house, taskId);
        if (key == null || key.isBlank() || key.indexOf(0) >= 0) {
            throw TaskProblem.invalid("Informe uma chave de idempotência.");
        }
        if (body == null || !body.isObject() || body.size() != 1 || !body.path("completedOn").isTextual()) {
            throw TaskProblem.invalid("Informe somente a data da realização.");
        }
        LocalDate completedOn = TaskInput.parseDate(body.path("completedOn").asText(), "Informe uma data de realização válida.");
        var replay = jdbc.sql("""
                SELECT id, task_id, completed_on, completed_by, next_due_on FROM house_task_completion
                WHERE house_id = :house AND task_id = :task AND completed_by = :actor
                    AND idempotency_key = sha256(convert_to(:key, 'UTF8'))
                """).param("house", house).param("task", taskId).param("actor", actor).param("key", key)
                .query(Completion.class).optional();
        if (replay.isPresent()) {
            Completion existing = replay.get();
            if (!existing.completedOn().equals(completedOn)) {
                throw TaskProblem.conflict("Essa confirmação já foi usada com outra data.");
            }
            return existing;
        }
        if (ifMatch != null && !ifMatch.trim().equals("\"" + task.version() + "\"")) {
            throw TaskProblem.conflict("A tarefa mudou em outra sessão. Consulte a versão atual.");
        }
        if (!task.status().equals("OPEN") || (task.lastCompletedOn() != null && !completedOn.isAfter(task.lastCompletedOn()))) {
            throw TaskProblem.conflict("Já existe uma conclusão para essa ocorrência ou data.");
        }

        LocalDate next = task.repeatEveryDays() == null ? null : completedOn.plusDays(task.repeatEveryDays());
        if (next != null && next.getYear() > 9999) throw TaskProblem.invalid("A próxima realização excederia o prazo suportado.");
        UUID completionId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO house_task_completion (id, house_id, task_id, completed_by, completed_on,
                    next_due_on, previous_due_on, previous_completion_id, idempotency_key)
                VALUES (:id, :house, :task, :actor, :date, :next, :previousDue, :previousCompletion,
                    sha256(convert_to(:key, 'UTF8')))
                """).param("id", completionId).param("house", house).param("task", taskId).param("actor", actor)
                .param("date", completedOn).param("next", next).param("previousDue", task.nextDueOn())
                .param("previousCompletion", task.lastCompletionId()).param("key", key).update();
        transition(house, taskId, next, next == null ? "COMPLETED" : "OPEN", completionId);
        return new Completion(completionId, taskId, completedOn, actor, next);
    }

    @Transactional
    public TaskService.Task reopen(OidcUser principal, UUID house, UUID taskId, UUID completionId) {
        UUID actor = tasks.authorizeWrite(principal, house);
        TaskService.Task task = tasks.find(house, taskId);
        if (!completionId.equals(task.lastCompletionId())) {
            throw TaskProblem.conflict("Somente a última conclusão vigente pode ser desfeita.");
        }
        var previous = jdbc.sql("""
                UPDATE house_task_completion SET reopened_at = now(), reopened_by = :actor
                WHERE house_id = :house AND task_id = :task AND id = :id AND reopened_at IS NULL
                RETURNING previous_due_on, previous_completion_id
                """).param("house", house).param("task", taskId).param("id", completionId).param("actor", actor)
                .query(Previous.class).optional()
                .orElseThrow(() -> TaskProblem.conflict("Essa conclusão já foi desfeita."));
        transition(house, taskId, previous.previousDueOn(), "OPEN", previous.previousCompletionId());
        return tasks.find(house, taskId);
    }

    private void transition(UUID house, UUID task, LocalDate due, String status, UUID completion) {
        long version = jdbc.sql("""
                UPDATE house_task SET next_due_on = :due, status = :status,
                    last_completion_id = :completion, version = version + 1
                WHERE house_id = :house AND id = :task RETURNING version
                """).param("due", due).param("status", status).param("completion", completion)
                .param("house", house).param("task", task).query(Long.class).single();
        events.publishEvent(new TaskChanged(house, task, version));
    }

    record Previous(LocalDate previousDueOn, UUID previousCompletionId) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Completion(UUID id, UUID taskId, LocalDate completedOn, UUID completedBy, LocalDate nextDueOn) {}
}
