package br.com.housemanager.task;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import br.com.housemanager.dashboard.HouseActivity;
import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
class TaskService {
    private static final String SELECT_TASK = """
                SELECT t.id, t.title, t.version, t.status, t.room, t.description,
                    t.repeat_every_days, t.next_due_on, t.last_completion_id, c.completed_on, a.ids
                FROM house_task t
                LEFT JOIN house_task_completion c ON c.id = t.last_completion_id
                CROSS JOIN LATERAL (
                    SELECT ARRAY(SELECT user_id FROM house_task_assignee
                                 WHERE house_id = t.house_id AND task_id = t.id ORDER BY user_id) AS ids
                ) a
                """;

    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher events;

    TaskService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
    }

    TaskList list(OidcUser principal, UUID house, Scope scope, Status status) {
        UUID user = identities.resolve(principal);
        String timeZone = jdbc.sql("""
                SELECT h.time_zone FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :user
                """).param("house", house).param("user", user).query(String.class).optional()
                .orElseThrow(TaskProblem::unavailable);
        List<Task> items = jdbc.sql(SELECT_TASK + """
                WHERE t.house_id = :house AND (:status = 'ALL' OR t.status = :status)
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = t.house_id AND m.user_id = :user)
                AND (:scope = 'HOUSE_PENDING' OR (:scope = 'MINE' AND :user = ANY(a.ids))
                    OR (:scope = 'UNASSIGNED' AND cardinality(a.ids) = 0))
                ORDER BY t.next_due_on NULLS LAST, t.created_at DESC, t.id
                """).param("house", house).param("user", user).param("scope", scope.name()).param("status", status.name())
                .query(TaskService::mapTask)
                .list();
        return new TaskList(timeZone, items);
    }

    @Transactional
    public Task create(OidcUser principal, UUID house, TaskInput input) {
        UUID user = authorizeWrite(principal, house);
        validateAssignees(house, input.assigneeIds());

        UUID taskId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO house_task (id, house_id, created_by_user_id, title, room, description,
                    repeat_every_days, next_due_on)
                VALUES (:id, :house, :user, :title, :room, :description, :repeat, :due)
                """).param("id", taskId).param("house", house).param("user", user).param("title", input.title())
                .param("room", input.room()).param("description", input.description())
                .param("repeat", input.repeatEveryDays()).param("due", input.dueOn()).update();
        insertAssignees(house, taskId, input.assigneeIds());
        HouseActivity.record(jdbc, house, user, "TASK", "Criou tarefa");
        events.publishEvent(new TaskCreated(house, taskId, 1));
        return find(house, taskId);
    }

    @Transactional
    public Task update(OidcUser principal, UUID house, UUID taskId, String version, JsonNode body) {
        UUID user = authorizeWrite(principal, house);
        Task current = find(house, taskId);
        requireVersion(current, version);
        TaskInput input = TaskInput.patch(body, current);
        validateAssignees(house, input.assigneeIds());
        boolean changedAssignees = !Set.copyOf(current.assigneeIds()).equals(Set.copyOf(input.assigneeIds()));
        jdbc.sql("""
                UPDATE house_task SET title = :title, room = :room, description = :description,
                    repeat_every_days = :repeat, next_due_on = :due, version = version + 1
                WHERE house_id = :house AND id = :id
                """).param("title", input.title()).param("room", input.room()).param("description", input.description())
                .param("repeat", input.repeatEveryDays()).param("due", input.dueOn())
                .param("house", house).param("id", taskId).update();
        if (changedAssignees) {
            jdbc.sql("DELETE FROM house_task_assignee WHERE house_id = :house AND task_id = :task")
                    .param("house", house).param("task", taskId).update();
            insertAssignees(house, taskId, input.assigneeIds());
        }
        Task updated = find(house, taskId);
        HouseActivity.record(jdbc, house, user, "TASK", "Editou tarefa");
        events.publishEvent(new TaskChanged(house, taskId, updated.version()));
        return updated;
    }

    @Transactional
    public void delete(OidcUser principal, UUID house, UUID taskId, String version) {
        authorizeWrite(principal, house);
        Task current = find(house, taskId);
        requireVersion(current, version);
        jdbc.sql("DELETE FROM house_task WHERE house_id = :house AND id = :task")
                .param("house", house).param("task", taskId).update();
        events.publishEvent(new TaskChanged(house, taskId, current.version() + 1));
    }

    private static void requireVersion(Task current, String version) {
        if (version == null || version.isBlank()) throw TaskProblem.versionRequired();
        if (!etag(current).equals(version.trim())) throw TaskProblem.versionMismatch();
    }

    static String etag(Task task) {
        return "\"" + task.version() + "\"";
    }

    private void validateAssignees(UUID house, List<UUID> ids) {
        if (!ids.isEmpty()) {
            int matching = jdbc.sql("""
                    SELECT count(*) FROM house_membership
                    WHERE house_id = :house AND user_id IN (:ids) AND role <> 'VISITOR'
                    """).param("house", house).param("ids", ids).query(Integer.class).single();
            if (matching != ids.size()) {
                throw TaskProblem.invalid("Selecione somente moradores com vínculo ativo nesta casa.");
            }
        }
    }

    private void insertAssignees(UUID house, UUID taskId, List<UUID> ids) {
        for (UUID assignee : ids) {
            jdbc.sql("INSERT INTO house_task_assignee (house_id, task_id, user_id) VALUES (:house, :task, :user)")
                    .param("house", house).param("task", taskId).param("user", assignee).update();
        }
    }

    Task find(UUID house, UUID id) {
        return jdbc.sql(SELECT_TASK + "WHERE t.house_id = :house AND t.id = :id")
                .param("house", house).param("id", id)
                .query(TaskService::mapTask).optional().orElseThrow(TaskProblem::missingTask);
    }

    private static Task mapTask(ResultSet row, int index) throws SQLException {
        return new Task(row.getObject("id", UUID.class), row.getString("title"), row.getLong("version"),
                row.getString("status"), row.getString("room"), row.getString("description"),
                List.of((UUID[]) row.getArray("ids").getArray()), row.getObject("repeat_every_days", Integer.class),
                row.getObject("next_due_on", LocalDate.class), row.getObject("completed_on", LocalDate.class),
                row.getObject("last_completion_id", UUID.class));
    }

    UUID authorizeWrite(OidcUser principal, UUID house) {
        UUID user = identities.resolve(principal);
        String role = lockMembership(house, user);
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) throw TaskProblem.forbidden();
        return user;
    }

    private String lockMembership(UUID house, UUID user) {
        jdbc.sql("""
                SELECT h.id FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :user FOR UPDATE OF h
                """).param("house", house).param("user", user).query(UUID.class).optional().orElseThrow(TaskProblem::unavailable);
        return jdbc.sql("SELECT role FROM house_membership WHERE house_id = :house AND user_id = :user")
                .param("house", house).param("user", user).query(String.class).optional()
                .orElseThrow(TaskProblem::unavailable);
    }

    enum Scope { MINE, UNASSIGNED, HOUSE_PENDING }
    enum Status { OPEN, COMPLETED, ALL }

    record TaskList(String timeZone, List<Task> items) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Task(UUID id, String title, long version, String status, String room, String description,
            List<UUID> assigneeIds, Integer repeatEveryDays, LocalDate nextDueOn, LocalDate lastCompletedOn, UUID lastCompletionId) {}
}
