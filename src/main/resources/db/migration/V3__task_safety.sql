-- Who is giving a dose, why it was not given, who had a task before it was moved, and one order per request.
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS started_at timestamp(6) with time zone;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS started_by uuid;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS refusal_kind character varying(255);
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS cancelled_at timestamp(6) with time zone;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS order_key uuid;
ALTER TABLE care_tasks ADD COLUMN IF NOT EXISTS order_hash character varying(64);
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

-- 0.125 mg was stored as 0.13. More decimals, and no value changes.
ALTER TABLE medication_details ALTER COLUMN amount TYPE numeric(38,4), ALTER COLUMN actual_amount_given TYPE numeric(38,4);

-- Open tasks that were started before this version: when and by whom is in the audit log. Without this they would look not
-- started once they are overdue, and could be moved to a second nurse while the first is giving the dose.
UPDATE care_tasks t SET started_at = a.at, started_by = a.actor_id
FROM (SELECT DISTINCT ON (resource_id) resource_id, "timestamp" AS at, actor_id FROM audit_log_entries
      WHERE action = 'START' AND resource_type = 'CARE_TASK' AND actor_id IS NOT NULL ORDER BY resource_id, seq DESC) a
WHERE t.public_id = a.resource_id AND t.started_at IS NULL AND t.status IN ('IN_PROGRESS', 'OVERDUE');
UPDATE care_tasks SET started_at = window_start, started_by = assigned_nurse_id WHERE started_at IS NULL AND status = 'IN_PROGRESS';
