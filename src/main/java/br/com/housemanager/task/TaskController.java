package br.com.housemanager.task;

import java.util.List;
import java.util.UUID;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/houses/{houseId}/tasks")
class TaskController {
    private final TaskService tasks;

    private final TaskCompletionService completions;

    TaskController(TaskService tasks, TaskCompletionService completions) {
        this.tasks = tasks;
        this.completions = completions;
    }

    @GetMapping
    ResponseEntity<List<TaskService.Task>> list(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestParam(defaultValue = "HOUSE_PENDING") TaskService.Scope scope,
            @RequestParam(defaultValue = "OPEN") TaskService.Status status) {
        var result = tasks.list(user, houseId, scope, status);
        return ResponseEntity.ok().header("X-House-Time-Zone", result.timeZone()).body(result.items());
    }

    @PostMapping
    ResponseEntity<TaskService.Task> create(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @RequestBody JsonNode body) {
        var task = tasks.create(user, houseId, TaskInput.parse(body));
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Long.toString(task.version())).body(task);
    }

    @PatchMapping("/{taskId}")
    ResponseEntity<TaskService.Task> update(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID taskId, @RequestHeader(value = "If-Match", required = false) String version,
            @RequestBody JsonNode body) {
        var task = tasks.update(user, houseId, taskId, version, body);
        return ResponseEntity.ok().eTag(TaskService.etag(task)).body(task);
    }

    @DeleteMapping("/{taskId}")
    ResponseEntity<Void> delete(@AuthenticationPrincipal OidcUser user, @PathVariable UUID houseId,
            @PathVariable UUID taskId, @RequestHeader(value = "If-Match", required = false) String version) {
        tasks.delete(user, houseId, taskId, version);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{taskId}/completions")
    ResponseEntity<TaskCompletionService.Completion> complete(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID taskId,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestHeader(value = "If-Match", required = false) String ifMatch, @RequestBody JsonNode body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(completions.complete(user, houseId, taskId, key, ifMatch, body));
    }

    @PostMapping("/{taskId}/completions/{completionId}/reopen")
    ResponseEntity<TaskService.Task> reopen(@AuthenticationPrincipal OidcUser user,
            @PathVariable UUID houseId, @PathVariable UUID taskId, @PathVariable UUID completionId) {
        var task = completions.reopen(user, houseId, taskId, completionId);
        return ResponseEntity.ok().eTag(Long.toString(task.version())).body(task);
    }

    @ExceptionHandler(TaskProblem.class)
    ResponseEntity<Problem> domain(TaskProblem failure) {
        return problem(failure.status, failure.code, failure.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<Problem> invalid() {
        return domain(TaskProblem.invalid("Confira os campos ou filtros enviados."));
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Problem> storageFailure() {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "TASK_STORAGE_FAILURE",
                "Não foi possível salvar ou consultar as tarefas.");
    }

    private static ResponseEntity<Problem> problem(HttpStatus status, String code, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(new Problem(status.getReasonPhrase(), status.value(), code, detail));
    }

    record Problem(String title, int status, String code, String detail) {}
}
