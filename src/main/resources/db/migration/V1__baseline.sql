-- The schema as Hibernate built it before Flyway. Databases from that time are taken over as version 1 without running this.

CREATE TABLE public.care_plans (
    id uuid NOT NULL,
    active boolean NOT NULL,
    cadence character varying(255) NOT NULL,
    created_by uuid NOT NULL,
    interval_hours integer NOT NULL,
    patient_id uuid NOT NULL,
    public_id uuid NOT NULL,
    protocol_id uuid NOT NULL
);

CREATE TABLE public.care_protocols (
    id uuid NOT NULL,
    cadence character varying(255) NOT NULL,
    interval_hours integer NOT NULL,
    name character varying(255) NOT NULL,
    task_type_id uuid NOT NULL
);

CREATE TABLE public.care_tasks (
    id uuid NOT NULL,
    assigned_nurse_id uuid,
    cancellation_reason character varying(255),
    cancelled_by uuid,
    care_plan_id uuid,
    care_plan_public_id uuid,
    completed_at timestamp(6) with time zone,
    created_at timestamp(6) with time zone,
    created_by uuid NOT NULL,
    deadline timestamp(6) with time zone NOT NULL,
    origin character varying(255) NOT NULL,
    overdue_at timestamp(6) with time zone,
    patient_id uuid NOT NULL,
    priority integer NOT NULL,
    public_id uuid NOT NULL,
    refusal_reason character varying(255),
    refused_at timestamp(6) with time zone,
    refused_by uuid,
    status character varying(255) NOT NULL,
    undo_window_expires_at timestamp(6) with time zone NOT NULL,
    ward_id uuid,
    window_start timestamp(6) with time zone NOT NULL,
    task_type_id uuid NOT NULL,
    CONSTRAINT care_tasks_origin_check CHECK (origin IN ('DOCTOR_ORDER', 'NURSING_CARE_PLAN')),
    CONSTRAINT care_tasks_status_check CHECK (status IN ('PENDING', 'IN_PROGRESS', 'COMPLETED', 'OVERDUE', 'CANCELLED', 'REFUSED', 'RETRACTED'))
);

CREATE TABLE public.discharged_patients (
    patient_id uuid NOT NULL,
    discharged_at timestamp(6) with time zone NOT NULL
);

CREATE TABLE public.medication_details (
    id uuid NOT NULL,
    actual_amount_given numeric(38,2),
    amount numeric(38,2) NOT NULL,
    care_task_id uuid NOT NULL,
    drug_name character varying(255) NOT NULL,
    frequency character varying(255) NOT NULL,
    instructions character varying(255),
    route character varying(255) NOT NULL,
    unit character varying(255) NOT NULL,
    CONSTRAINT medication_details_route_check CHECK (route IN ('ORAL', 'INTRAVENOUS', 'INTRAMUSCULAR', 'SUBCUTANEOUS', 'TOPICAL', 'INHALATION', 'RECTAL', 'SUBLINGUAL')),
    CONSTRAINT medication_details_unit_check CHECK (unit IN ('MILLIGRAM', 'GRAM', 'MICROGRAM', 'MILLILITRE', 'TABLET', 'DROP', 'IU'))
);

CREATE TABLE public.outbox_events (
    id uuid NOT NULL,
    attempts integer NOT NULL,
    created_at timestamp(6) with time zone NOT NULL,
    event_type character varying(255) NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    last_attempt_at timestamp(6) with time zone,
    next_retry_at timestamp(6) with time zone NOT NULL,
    payload text NOT NULL,
    status character varying(255) NOT NULL,
    CONSTRAINT outbox_events_status_check CHECK (status IN ('PENDING', 'SENT', 'DELIVERED', 'FAILED', 'DEAD_LETTER'))
);

CREATE TABLE public.task_type_definitions (
    id uuid NOT NULL,
    default_priority integer NOT NULL,
    name character varying(255) NOT NULL,
    requires_doctor_order boolean NOT NULL
);

ALTER TABLE ONLY public.care_plans
    ADD CONSTRAINT care_plans_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.care_protocols
    ADD CONSTRAINT care_protocols_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.care_tasks
    ADD CONSTRAINT care_tasks_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.discharged_patients
    ADD CONSTRAINT discharged_patients_pkey PRIMARY KEY (patient_id);

ALTER TABLE ONLY public.medication_details
    ADD CONSTRAINT medication_details_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT outbox_events_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.task_type_definitions
    ADD CONSTRAINT task_type_definitions_pkey PRIMARY KEY (id);

ALTER TABLE ONLY public.care_tasks
    ADD CONSTRAINT ukju88m8kg8pwjc51cc5p8sgt5r UNIQUE (public_id);

ALTER TABLE ONLY public.care_plans
    ADD CONSTRAINT ukjx88qk1opu56t6bqkyg6lxi0v UNIQUE (public_id);

ALTER TABLE ONLY public.medication_details
    ADD CONSTRAINT ukncs72ddpn3c37hao078fyspcu UNIQUE (care_task_id);

ALTER TABLE ONLY public.outbox_events
    ADD CONSTRAINT ukndatjktgs02jyasj8s7onvfsb UNIQUE (idempotency_key);

ALTER TABLE ONLY public.task_type_definitions
    ADD CONSTRAINT ukteq3cduxsh0gj7dyb16un8omk UNIQUE (name);

CREATE INDEX idx_outbox_status_retry ON public.outbox_events USING btree (status, next_retry_at);

ALTER TABLE ONLY public.care_protocols
    ADD CONSTRAINT fk7fo4k8vp5o3rbgnmsqqqw9ack FOREIGN KEY (task_type_id) REFERENCES public.task_type_definitions(id);

ALTER TABLE ONLY public.care_plans
    ADD CONSTRAINT fkld1ei4ih8ft35g3p9gru80127 FOREIGN KEY (protocol_id) REFERENCES public.care_protocols(id);

ALTER TABLE ONLY public.care_tasks
    ADD CONSTRAINT fkt7kd42fjw215355y3sdruu9kj FOREIGN KEY (task_type_id) REFERENCES public.task_type_definitions(id);

