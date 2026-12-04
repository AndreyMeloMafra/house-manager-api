CREATE TABLE house_task (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL REFERENCES house(id) ON DELETE CASCADE,
    created_by_user_id uuid NOT NULL REFERENCES app_user(id),
    title text NOT NULL CHECK (length(title) > 0),
    room text,
    description text,
    repeat_every_days integer CHECK (repeat_every_days > 0),
    next_due_on date,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'COMPLETED')),
    version bigint NOT NULL DEFAULT 1,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (house_id, id)
);

CREATE INDEX house_task_pending_idx ON house_task (house_id, next_due_on, created_at, id)
    WHERE status = 'OPEN';

CREATE TABLE house_task_assignee (
    house_id uuid NOT NULL,
    task_id uuid NOT NULL,
    user_id uuid NOT NULL,
    PRIMARY KEY (house_id, task_id, user_id),
    FOREIGN KEY (house_id, task_id) REFERENCES house_task(house_id, id) ON DELETE CASCADE,
    FOREIGN KEY (house_id, user_id) REFERENCES house_membership(house_id, user_id) ON DELETE CASCADE
);

CREATE INDEX house_task_assignee_member_idx ON house_task_assignee (house_id, user_id);
