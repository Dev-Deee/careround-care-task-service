-- Who is giving a dose, why it was not given, who had a task before it was moved, and one order per request.
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS started_at timestamp(6) with time zone;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS started_by uuid;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS refusal_kind character varying(255);
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS cancelled_at timestamp(6) with time zone;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS order_key uuid;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS previous_nurse_id uuid;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS previous_started_at timestamp(6) with time zone;

CREATE UNIQUE INDEX IF NOT EXISTS ux_care_tasks_order_key ON care_tasks (created_by, order_key);

CREATE TABLE IF NOT EXISTS care_task_moves (
    id uuid NOT NULL,
    task_public_id uuid NOT NULL,
    from_nurse_id uuid,
    to_nurse_id uuid NOT NULL,
    moved_by uuid NOT NULL,
    moved_at timestamp(6) with time zone NOT NULL,
    was_started_at timestamp(6) with time zone,
    CONSTRAINT care_task_moves_pkey PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS ix_care_task_moves_task ON care_task_moves (task_public_id);
