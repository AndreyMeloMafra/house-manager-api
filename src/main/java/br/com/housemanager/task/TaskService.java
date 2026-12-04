package br.com.housemanager.task;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import br.com.housemanager.session.UserIdentityRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class TaskService {
    private final JdbcClient jdbc;
    private final UserIdentityRepository identities;
    private final ApplicationEventPublisher events;

    TaskService(JdbcClient jdbc, UserIdentityRepository identities, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.events = events;
    }

    TaskList list(OidcUser principal, UUID house, Scope scope) {
        UUID user = identities.resolve(principal);
        String timeZone = jdbc.sql("""
                SELECT h.time_zone FROM house h JOIN house_membership m ON m.house_id = h.id
                WHERE h.id = :house AND m.user_id = :user
                """).param("house", house).param("user", user).query(String.class).optional()
                .orElseThrow(TaskProblem::unavailable);
        List<Task> items = jdbc.sql("""
                SELECT t.id, t.title, t.version, t.status, t.room, t.description,
                    t.repeat_every_days, t.next_due_on, a.ids
                FROM house_task t
                CROSS JOIN LATERAL (
                    SELECT ARRAY(SELECT user_id FROM house_task_assignee
                                 WHERE house_id = t.house_id AND task_id = t.id ORDER BY user_id) AS ids
                ) a
                WHERE t.house_id = :house AND t.status = 'OPEN'
                AND EXISTS (SELECT 1 FROM house_membership m WHERE m.house_id = t.house_id AND m.user_id = :user)
                AND (:scope = 'HOUSE_PENDING' OR (:scope = 'MINE' AND :user = ANY(a.ids))
                    OR (:scope = 'UNASSIGNED' AND cardinality(a.ids) = 0))
                ORDER BY t.next_due_on NULLS LAST, t.created_at DESC, t.id
                """).param("house", house).param("user", user).param("scope", scope.name())
                .query((row, index) -> new Task(row.getObject("id", UUID.class), row.getString("title"),
                        row.getLong("version"), row.getString("status"), row.getString("room"),
                        row.getString("description"), List.of((UUID[]) row.getArray("ids").getArray()),
                        row.getObject("repeat_every_days", Integer.class), row.getObject("next_due_on", LocalDate.class)))
                .list();
        return new TaskList(timeZone, items);
    }

    @Transactional
    public Task create(OidcUser principal, UUID house, TaskInput input) {
        UUID user = identities.resolve(principal);
        String role = lockMembership(house, user);
        if (!role.equals("RESIDENT") && !role.equals("CREATOR_RESIDENT")) throw TaskProblem.forbidden();
        if (!input.assigneeIds().isEmpty()) {
            int matching = jdbc.sql("""
                    SELECT count(*) FROM house_membership
                    WHERE house_id = :house AND user_id IN (:ids) AND role <> 'VISITOR'
                    """).param("house", house).param("ids", input.assigneeIds()).query(Integer.class).single();
            if (matching != input.assigneeIds().size()) {
                throw TaskProblem.invalid("Selecione somente moradores com vínculo ativo nesta casa.");
            }
        }

        UUID taskId = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO house_task (id, house_id, created_by_user_id, title, room, description,
                    repeat_every_days, next_due_on)
                VALUES (:id, :house, :user, :title, :room, :description, :repeat, :due)
                """).param("id", taskId).param("house", house).param("user", user).param("title", input.title())
                .param("room", input.room()).param("description", input.description())
                .param("repeat", input.repeatEveryDays()).param("due", input.dueOn()).update();
        for (UUID assignee : input.assigneeIds()) {
            jdbc.sql("INSERT INTO house_task_assignee (house_id, task_id, user_id) VALUES (:house, :task, :user)")
                    .param("house", house).param("task", taskId).param("user", assignee).update();
        }
        events.publishEvent(new TaskCreated(house, taskId, 1));
        return new Task(taskId, input.title(), 1, "OPEN", input.room(), input.description(),
                input.assigneeIds().stream().sorted((left, right) -> left.toString().compareTo(right.toString())).toList(),
                input.repeatEveryDays(), input.dueOn());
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

    record TaskList(String timeZone, List<Task> items) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Task(UUID id, String title, long version, String status, String room, String description,
            List<UUID> assigneeIds, Integer repeatEveryDays, LocalDate nextDueOn) {}
}
