CREATE TABLE house_task_completion (
    id uuid PRIMARY KEY,
    house_id uuid NOT NULL,
    task_id uuid NOT NULL,
    completed_by uuid NOT NULL REFERENCES app_user(id),
    completed_on date NOT NULL,
    next_due_on date,
    previous_due_on date,
    previous_completion_id uuid REFERENCES house_task_completion(id),
    idempotency_key bytea NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    reopened_at timestamptz,
    reopened_by uuid REFERENCES app_user(id),
    FOREIGN KEY (house_id, task_id) REFERENCES house_task(house_id, id) ON DELETE CASCADE,
    UNIQUE (house_id, task_id, completed_by, idempotency_key)
);

CREATE UNIQUE INDEX house_task_completion_active_date_idx
    ON house_task_completion (house_id, task_id, completed_on) WHERE reopened_at IS NULL;

ALTER TABLE house_task ADD COLUMN last_completion_id uuid REFERENCES house_task_completion(id);
