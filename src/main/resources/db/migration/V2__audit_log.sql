-- The audit log (Phase 11b). A database that already ran 11b has these tables; there this changes nothing.
CREATE TABLE IF NOT EXISTS audit_log_entries (
    seq bigint NOT NULL,
    action character varying(255) NOT NULL,
    actor_id uuid,
    actor_role character varying(255) NOT NULL,
    entry_hash character varying(64) NOT NULL,
    patient_id uuid,
    previous_hash character varying(64),
    reason character varying(500),
    resource_id uuid,
    resource_type character varying(255) NOT NULL,
    "timestamp" timestamp(6) with time zone NOT NULL,
    ward_check character varying(255) NOT NULL,
    ward_context uuid,
    occurred_at timestamp(6) with time zone,
    CONSTRAINT audit_log_entries_pkey PRIMARY KEY (seq),
    CONSTRAINT uksr2ii6vp34rw8uycp63yh9q2j UNIQUE (entry_hash),
    CONSTRAINT audit_log_entries_ward_check_check CHECK (ward_check IN ('IN_WARD', 'OUT_OF_WARD', 'WARD_UNKNOWN', 'SYSTEM'))
);

-- These two came later than the tables, in case a database only ran the first version of 11b.
ALTER TABLE audit_log_entries ADD COLUMN IF NOT EXISTS occurred_at timestamp(6) with time zone;

CREATE INDEX IF NOT EXISTS idx_audit_actor ON audit_log_entries (actor_id, seq);
CREATE INDEX IF NOT EXISTS idx_audit_patient ON audit_log_entries (patient_id, seq);

CREATE TABLE IF NOT EXISTS audit_missed_entries (
    id uuid NOT NULL,
    action character varying(255) NOT NULL,
    actor_id uuid,
    actor_role character varying(255) NOT NULL,
    added_at timestamp(6) with time zone,
    added_seq bigint,
    cause character varying(255) NOT NULL,
    occurred_at timestamp(6) with time zone NOT NULL,
    patient_id uuid,
    "position" integer,
    reason character varying(500),
    resource_id uuid,
    resource_type character varying(255) NOT NULL,
    ward_check character varying(255) NOT NULL,
    ward_context uuid,
    CONSTRAINT audit_missed_entries_pkey PRIMARY KEY (id),
    CONSTRAINT audit_missed_entries_ward_check_check CHECK (ward_check IN ('IN_WARD', 'OUT_OF_WARD', 'WARD_UNKNOWN', 'SYSTEM'))
);

ALTER TABLE audit_missed_entries ADD COLUMN IF NOT EXISTS "position" integer;
