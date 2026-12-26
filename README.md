# careround-care-task-service

Care protocols, care plans and the care tasks they generate, including medication tasks. HTTP 8086, gRPC 9094,
DB `careround_care_task_db`.

- **REST:** `/api/v1/care-protocols`, `/api/v1/care-plans`, `/api/v1/care-tasks`
  (`/{id}/start`, `/complete`, `/cancel`, `/refuse`), `/api/v1/care-tasks/{careTaskId}/medication-details`,
  `/api/v1/task-type-definitions`.
- **Events (outbox → Kafka):** `MEDICATION_ADMINISTERED` when a medication task is completed (on time or late);
  `MEDICATION_OVERDUE` / `TASK_OVERDUE` when the overdue timer fires (see below).
- **gRPC server (9094):** `CareTaskQueryService` (pending task ids per patient, used by round-service).
- **gRPC clients:** patient-service `PatientExists` (9090; task/plan create → unknown patient 404,
  unreachable 503), ward-service `IsActiveChargeNurse` (9093; stats authorisation, unreachable 503).
- **Scheduled:** `CarePlanScheduler` (generates tasks on each plan's cadence), outbox publisher, `OverdueWorker`
  (overdue timer poll + reconciliation). Three scheduler threads (`spring.task.scheduling.pool.size`).
- **Redis** (`careround-redis`, 6379): the overdue timer index only. Postgres is the truth; Redis can be wiped.

## Read side (lists, aggregates)

All reads need a valid JWT. Paged lists use `page` (0-based) and `size` (default 20, max 100; larger is clamped)
and return `{items, page, size, total}`. Malformed ids/enums/instants → 400.

| Endpoint | Who | Notes |
|---|---|---|
| `GET /api/v1/care-tasks?wardId&patientId&assignedNurseId&mine&unassigned&status&priorityLevel&priority&overdueDerived&page&size` | any authenticated | At least one of `wardId`, `patientId`, `assignedNurseId`, `mine=true` (400 otherwise). `mine=true` = assigned to the caller. `RETRACTED` only with `status=RETRACTED`. Sort `deadline` asc, `createdAt`, `id`. |
| `POST /api/v1/care-tasks/medication-orders` | DOCTOR | `{idempotencyKey, patientId, taskTypeId, priorityLevel?, assignedNurseId?, windowStart, deadline, medication: {drugName, amount, unit, route, frequency, instructions?}}`. The task and its medicine are saved together. 201; the same key again: 200 with the first order, never a second one; the same key for another medicine or patient: 409. |
| `POST /api/v1/care-tasks/{id}/move` | NURSE in charge of the ward (checked live) | `{nurseId}`: a nurse clocked in on the ward (else 409). Any open task, except one that was started by a nurse who is still clocked in (409: it may be half done). `previousNurseId` and `previousStartedAt` say who had it; every move is kept in `care_task_moves`. |
| `POST /api/v1/care-tasks/{id}/refuse` | the assigned NURSE | `{reason, kind}`, `kind` = `PATIENT_REFUSED` or `UNSAFE` (default). Also an `OVERDUE` order. |
| `POST /api/v1/care-tasks/{id}/cancel` | creator, assigned nurse, or for a doctor's order any DOCTOR of the patient's ward | `{reason}`. Open tasks only. |
| `GET /api/v1/care-tasks/medication-log?patientId&page&size` | DOCTOR | The caller's own medication orders (tasks with medication details) for the patient: drug/dose/route, `status`, `administeredAt` (= `completedAt`), `administeredByNurseId`, `overdueDerived`, `startedAt`, and why it was not given (`refusalKind`, `refusalReason`, `cancellationReason`, who and when). Sort `deadline` desc. |
| `GET /api/v1/care-tasks/stats?wardId&from&to` | ADMIN, or the ward's active charge nurse | `from`/`to` ISO instants, defaults `now − 24h` / `now + 24h` (so tasks due later today count), `from < to`. `total`, `byStatus`, `byPriority`, `completionRate` (COMPLETED / total, null if 0) cover tasks with `deadline` in `[from, to)`, RETRACTED excluded. `overdueDerived` and `oldestOverdueAgeSeconds` are the ward's *current* open-and-late tasks, regardless of window. Other roles / non-charge nurses 403; ward-service down 503 for nurses (admins are not checked). |

**Derived overdue.** `overdueDerived` = status `OVERDUE`, or `PENDING`/`IN_PROGRESS` with `deadline < now` (a
timer that has not fired yet, at most a poll interval). `status=OVERDUE` filters the stored state. Stats'
`overdueDerived` / `oldestOverdueAgeSeconds` use the same rule.

**Task fields added (additive):** `wardId` (the patient's ward at creation, from patient-service), `createdAt`,
`completedAt`, `overdueDerived`, `taskTypeId`, `carePlanPublicId`. Medication details add `careTaskPublicId`;
the `MEDICATION_ADMINISTERED` payload adds `careTaskPublicId`.

**Deprecated (kept, still populated):** `CareTaskResponse.carePlanId` (internal plan id for scheduler tasks, or
whatever a client sent) → use `carePlanPublicId`. `MedicationDetailsResponse.careTaskId` and the
`MEDICATION_ADMINISTERED` payload's `careTaskId` (internal task id) → use `careTaskPublicId`. Create requests
take the plan's **publicId** in `carePlanId` (an unknown plan → 404).

**PRD path → built path.**

| PRD | Built |
|---|---|
| `GET /wards/{wardId}/care-tasks` | `GET /api/v1/care-tasks?wardId=` |
| `GET /patients/{id}/care-tasks` | `GET /api/v1/care-tasks?patientId=` |
| — (nurse's own work list) | `GET /api/v1/care-tasks?mine=true` |
| FR-12.4 per-patient medication log (no path in PRD) | `GET /api/v1/care-tasks/medication-log?patientId=` |
| — (ward supervision aggregate) | `GET /api/v1/care-tasks/stats?wardId=` |

**Rows created before these columns** have `ward_id`, `created_at`, `care_plan_public_id` null: they do not
appear in `wardId` lists or stats. One-off backfill (not run):

```sql
-- careround_care_task_db: plan publicIds for scheduler-generated tasks
UPDATE care_tasks t SET care_plan_public_id = p.public_id
  FROM care_plans p WHERE t.care_plan_id = p.id AND t.care_plan_public_id IS NULL;
-- ward_id needs patient data from careround_patient_db; export (public_id, ward_id) from patients,
-- load it into a temp table here, then:
UPDATE care_tasks t SET ward_id = x.ward_id FROM tmp_patient_wards x
  WHERE t.patient_id = x.public_id AND t.ward_id IS NULL;
```

## Audit log and access outside the ward (11b)

- **Another ward needs a reason.** Opening or changing a patient whose ward is not the caller's takes the header
  `X-Access-Reason` (5 to 500 characters). Without it: 403 with `"code": "REASON_REQUIRED"`, and nothing is read or changed; ask for
  a reason and repeat the request. With it the access is immediate and flagged for admins. Do not put clinical details in it.
  Admins have no ward, so they always need one. `app.break-glass.require-reason=false` only stops asking; flagging stays.
- A discharged patient is judged by the ward they left. If the ward cannot be found out, the access goes on and is flagged as
  "ward unknown".
- A nurse's own list (`mine=true`) never needs a reason, so that nobody misses a task they were given; working on it does. It is flagged all the same. Ward
  statistics open no patient and are not audited.
- **Every change** leaves an entry in `audit_log_entries`, in the same transaction: no entry, no change, **except for work of the system itself** (next point). Reads inside the own ward
  leave one entry per person, ward and kind of data every 15 minutes; every read outside it leaves its own.
- **Work of the system wins over the audit log**: marking tasks overdue (and so their alerts), cancelling tasks and stopping care plans after a
  discharge, and creating the next task of a care plan go ahead even if the entry cannot be written or the log does not answer. The missed entry is
  kept in `audit_missed_entries`, logged at ERROR (`AUDIT a change that must not wait went ahead WITHOUT its entry`) and listed for admins at
  `GET /api/v1/care-tasks/audit/missed`. Every 30 s the service tries to add it to the chain, marked `late` with `occurredAt` = when it really
  happened. If it cannot be kept either, that ERROR line is the only record. Until it is added, nothing protects it from being changed in the
  database. What a person does is still refused without its entry.
- Entries are chained by SHA-256 and numbered without gaps. The chain is checked every night (`app.audit.verify-cron`); its newest entry goes to
  the Kafka topic `audit.checkpoints` (kept for ever) every 5 minutes. A break is logged at ERROR with `AUDIT the chain is broken`.
- Admins: `GET /api/v1/care-tasks/audit?flagged=true&patientId&actorId&from&to&page&size` and `GET /api/v1/care-tasks/audit/verify` (`missedWaiting` = entries still to be added).
- Entries hold ids only: no names, note text, phone numbers or codes.
- The database user the service uses should only be able to add rows to that table: `infra/up.sh` in the gateway repository creates it (`careround_care_task_app`, see
  `infra/full/audit-user.sql`). Its tables then belong to the owner, who runs the migrations (`DB_MIGRATION_USERNAME`).

## Priority

`priorityLevel` (`LOW`, `MEDIUM`, `HIGH`) is the field to use. The int `priority` is **deprecated** but still
accepted and returned: 1 or less → LOW, 2 → MEDIUM, 3 or more → HIGH. The level is **derived from the stored
int** (no column, nothing to backfill); a request with only `priorityLevel` stores 1 / 2 / 3. Sending neither, or
both disagreeing (e.g. `priority: 1, priorityLevel: HIGH`) → 400. The same applies to task types
(`defaultPriority` / `defaultPriorityLevel`).

**Default from the task type (FR-2.3):** when a care task is created with **neither** `priorityLevel` nor
`priority`, it takes the task type's `defaultPriority` (the stored int is copied as is, so `priorityLevel` is the
type's `defaultPriorityLevel`). An explicit value always wins over the default; both sent and disagreeing is still
400. Task types themselves still require a priority. Responses add `priorityLevel` / `defaultPriorityLevel`; the list
takes `priorityLevel`; stats add `byPriorityLevel` (`byPriority` deprecated).

**Medication task types should be configured with `defaultPriorityLevel: HIGH`** (FR-2.3, "medication defaults
high"). Nothing forces it. `MEDICATION_OVERDUE` does not depend on priority.

## OVERDUE (PRD §8.3)

`OVERDUE` is a stored state, set by a per-task timer:

- **Queue.** Redis ZSET `careround:task-deadlines` (`app.overdue.queue-key`): member = task `publicId`, score =
  deadline epoch-ms. `ZADD` after commit on create and care-plan generation; `ZREM` after commit on complete,
  cancel, refuse and retract. These run on one background thread (ordered; backlog `app.overdue.enqueue-backlog`,
  1000, then dropped), so a task write neither fails nor waits when Redis is down. Queue errors and drops only log
  WARN; reconciliation re-queues. Redis timeouts (command and connect) are 500 ms.
- **Worker.** Every `app.overdue.poll-ms` (2000) it reads due members (`ZRANGEBYSCORE -inf now LIMIT 0
  app.overdue.batch-size`) and claims each with `ZREM`; only the instance that removed it fires it, so several
  instances are safe. Firing is one transaction with a row lock: a task still `PENDING`/`IN_PROGRESS` whose deadline
  has passed becomes `OVERDUE` with `overdueAt`, and its outbox event is written; anything else is a no-op. If the
  transaction fails the member is re-queued at now + `app.overdue.retry-backoff-ms` (30 s).
- **Reconciliation.** At startup and every `app.overdue.reconcile-ms` (300000): every open task is re-`ZADD`ed, and
  open tasks already past their deadline are fired straight from Postgres (works with Redis down). Open tasks late
  by more than `app.overdue.backfill-max-age-hours` (24) become `OVERDUE` **without** events; the count is logged at
  INFO (first run against old data).
- **Transitions.** Only `PENDING → OVERDUE` and `IN_PROGRESS → OVERDUE`. An `OVERDUE` task can still be started
  (claimed if unassigned; it **stays** `OVERDUE`) and completed by its assigned nurse; late medication still
  publishes `MEDICATION_ADMINISTERED`. Cancel is unchanged (allowed); a late order can also be refused, which publishes `TASK_CANCELLED` so that its alert closes. `GetPendingTaskIds` (round-service's acknowledge gate) includes
  `OVERDUE` tasks.

**Events** (outbox, same transaction as the flip; Kafka record key = idempotency key):

| Event | When | Key | Payload |
|---|---|---|---|
| `MEDICATION_OVERDUE` | the task is medication | `medication-overdue-{taskId}` | `taskPublicId, patientId, wardId (nullable), prescribedBy, priority (level), deadline, occurredAt` |
| `TASK_OVERDUE` | not medication and `priorityLevel = HIGH` | `task-overdue-{taskId}` | `taskPublicId, patientId, wardId, type (task type name), priority, deadline, occurredAt` |
| `TASK_COMPLETED` | a task that had gone `OVERDUE` (medication or not) completes; never for a task completed on time | `task-completed-{taskId}` | `taskPublicId, patientId, wardId (nullable), completedBy, occurredAt` (= `completedAt`) |
| `MEDICATION_NOT_GIVEN` | a medicine is refused, or cancelled by someone other than the doctor who ordered it | `medication-not-given-{taskId}` | `taskPublicId, patientId, wardId (nullable), prescribedBy, outcome (REFUSED or CANCELLED), refusalKind (nullable), actor, occurredAt`; never the reason |
| `TASK_CANCELLED` | a task that had gone `OVERDUE` is cancelled, refused or retracted by a person; never for a task cancelled on time, nor by a discharge (`PATIENT_DISCHARGED` covers that) | `task-cancelled-{taskId}` | `taskPublicId, patientId, wardId (nullable), cancelledBy, occurredAt` |
| — | anything else | — | none: passive dashboard flag only (FR-2.7) |
| `MEDICATION_ADMINISTERED` (existing) | a medication task completes | `medication-administered-{taskId}` | unchanged, plus `wardId` and `occurredAt` (= `completedAt`) |

**Medication rule** (`MedicationRule.isMedication`, shared by both events): `origin = DOCTOR_ORDER` **and** a
`MedicationDetails` row exists, decided when the event is built (details attached after creation but before the
deadline count). A doctor order without details is a normal task: `TASK_OVERDUE` if HIGH, otherwise nothing.

## Discharge (Phase 10c)

Consumes `PATIENT_DISCHARGED` (patient-service). First the patient's active care plans are deactivated, so the
care-plan sweep generates no more tasks for them. Then every task of the patient that is still owed (PENDING, IN_PROGRESS,
OVERDUE) becomes CANCELLED with `cancelledBy` = the system actor `00000000-0000-0000-0000-000000000000` and
`cancellationReason` = `PATIENT_DISCHARGED`. COMPLETED, REFUSED, RETRACTED and already cancelled tasks are left alone.
No outbox event is written (no `TASK_COMPLETED`, no `MEDICATION_ADMINISTERED`). Each cancelled task leaves the
deadline queue after commit; a timer that fires anyway finds the task CANCELLED and does nothing. The tasks are
row-locked in id order; a redelivery finds nothing to cancel. Failures are retried 1/2/4/8 s, then go to
`PATIENT_DISCHARGED-dlt`; an event without a valid `patientPublicId` goes there at once.

Every task status change (start, complete, cancel, refuse, retract) takes the same row lock, so a change racing the
cancellation never overwrites it: the second one to commit sees the first's result (409 after the cancellation).

**No new work for a discharged patient (Phase 10d).** Creating a task or a care plan asks patient-service first
(discharged → 409, unreachable → 503). Then it takes a Postgres lock for the patient
(`pg_advisory_xact_lock`), checks `discharged_patients` again and only then saves. The discharge handler takes the same
lock, records the patient in `discharged_patients`, deactivates the plans and cancels the tasks, all in one transaction. So
whichever comes first, no task stays open. The care-plan job does the same with one transaction per plan; a plan that fails
is logged and the others still run. Lock order: patient, care plans, tasks; never held during a gRPC call. If readmission
is ever added it must delete the patient's row.

## Errors

Every error uses the body `{"status", "error", "message", "timestamp"}`.

- A path no endpoint maps (e.g. a collection root with a trailing slash, or a wrong sub-path) → **404**
  `No endpoint <METHOD> <path>`. A wrong HTTP method on a mapped path → 405, unsupported content type → 415,
  malformed JSON → 400.
- Unknown patient on task/plan create → 404; patient-service or ward-service unreachable → 503.
- Anything unexpected → 500 with a generic message; the exception is logged at ERROR with its stack trace.

## Environment variables

Copy `.env.example` to `.env` (gitignored) and fill in real values. `main()` loads `.env` into system properties;
plain environment variables work too.

| Variable | Purpose |
|---|---|
| `DB_USERNAME` | Postgres user (infra of careround-api-gateway: careround-postgres) |
| `DB_PASSWORD` | Postgres password |
| `JWT_PUBLIC_KEY` | RSA public key used to verify access tokens; same value in every service. PEM on one line, `|` for newlines |
| `KAFKA_BOOTSTRAP_SERVERS` | Kafka (infra of careround-api-gateway: careround-kafka) |
| `CARE_TASK_GRPC_BIND_ADDRESS` | address the gRPC server (9094) listens on; default `127.0.0.1`, this machine only. The calls carry no login: never publish the port |

## Run

Needs the infrastructure of careround-api-gateway (`infra/bootstrap.sh`: Postgres, Kafka, Redis) and a `.env`.

```bash
./mvnw clean package -DskipTests && java -XX:+ExitOnOutOfMemoryError -jar target/careround-care-task-service-0.0.1-SNAPSHOT.jar
```

The whole system in containers: `careround-api-gateway/infra/up.sh`. After an `OutOfMemoryError` the service exits; its container is then started again.

**Database schema.** Flyway owns it (`src/main/resources/db/migration`); Hibernate only checks that it fits and the service does not start if it does not.
Change it with a new `V<n>__<what>.sql`, never by editing one that has run. A database from before Flyway is taken over as version 1 at the first start. Missing columns are no longer added by themselves: first run the last
version without Flyway once (`git log` before phase 12), with the manual SQL this README names, then this one.
If the service runs as a user who may not alter tables, set `DB_MIGRATION_USERNAME` and `DB_MIGRATION_PASSWORD` to the owner. Before the first start on an
empty database the owner has to run `ALTER DEFAULT PRIVILEGES GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO <service user>`. After that first start the owner
has to run `infra/full/audit-user.sql` from the gateway repository: without it the service user could change or remove audit entries.


Clients reach the REST API through the gateway on `http://localhost:8080`; the service port also works directly.

## Who is doing a task

`startedAt` and `startedBy` are set by `/start`, also on an `OVERDUE` task, which keeps its status: a late dose that somebody is giving
already can be told from one that nobody has touched. Every task answer carries `medication` (null for other tasks).
