package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import com.dayo.careround.caretaskservice.data.repositories.OutboxEventRepository;
import com.dayo.careround.caretaskservice.data.repositories.TaskTypeDefinitionRepository;
import com.dayo.careround.caretaskservice.dto.request.CancelCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.CreateCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.RefuseCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.response.CareTaskResponse;
import com.dayo.careround.caretaskservice.exception.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.transaction.Transactional;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.repositories.CarePlanRepository;
import com.dayo.careround.caretaskservice.exception.CarePlanNotFoundException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class CareTaskService {

    private static final Duration UNDO_WINDOW = Duration.ofSeconds(10);

    private final CareTaskRepository careTaskRepository;
    private final TaskTypeDefinitionRepository taskTypeDefinitionRepository;
    private final OutboxEventRepository outboxEventRepository;
    private final CarePlanRepository carePlanRepository;
    private final PatientLookupClient patientLookupClient;
    private final ObjectMapper objectMapper;
    private final MedicationRule medicationRule;
    private final OverdueScheduler overdueScheduler;
    private final PatientGate patientGate;
    private final PatientAccess access;

    @Transactional
    public CareTaskResponse create(UUID createdBy, String creatorRole, CreateCareTaskRequest request) {
        TaskTypeDefinition taskType = taskTypeDefinitionRepository.findById(request.taskTypeId())
                .orElseThrow(() -> new TaskTypeNotFoundException("No task type with that id"));

        // Rule 1: if this task type requires a doctor's order, origin MUST be DOCTOR_ORDER,
        // regardless of who is creating it.
        if (taskType.isRequiresDoctorOrder() && request.origin() != CareTaskOrigin.DOCTOR_ORDER) {
            throw new InvalidTaskOriginException(
                    "This task type requires a doctor's order — origin must be DOCTOR_ORDER");
        }

        // Rule 1b: only a Doctor may create a DOCTOR_ORDER task; only a Nurse may create a
        // NURSING_CARE_PLAN task.
        if (request.origin() == CareTaskOrigin.DOCTOR_ORDER && !"DOCTOR".equals(creatorRole)) {
            throw new InvalidTaskOriginException("Only a doctor may create a DOCTOR_ORDER task");
        }
        if (request.origin() == CareTaskOrigin.NURSING_CARE_PLAN && !"NURSE".equals(creatorRole)) {
            throw new InvalidTaskOriginException("Only a nurse may create a NURSING_CARE_PLAN task");
        }

        CareTask task = new CareTask();
        task.setPatientId(request.patientId());
        task.setWardId(patientLookupClient.wardOf(request.patientId()));
        task.setType(taskType);
        // FR-2.3: neither priority field sent -> the task type's defaultPriority (stored as is; level derived from it).
        task.setPriority(PriorityLevel.resolve(request.priority(), request.priorityLevel(), "priority",
                taskType.getDefaultPriority()));
        task.setOrigin(request.origin());
        task.setCarePlanId(request.carePlanId());
        if (request.carePlanId() != null) {
            // carePlanId from a client is the plan's publicId (the id the API returns).
            CarePlan plan = carePlanRepository.findByPublicId(request.carePlanId())
                    .orElseThrow(() -> new CarePlanNotFoundException("No care plan with that public id"));
            task.setCarePlanPublicId(plan.getPublicId());
        }
        task.setAssignedNurseId(request.assignedNurseId()); // nullable — leaves it poolable
        task.setWindowStart(request.windowStart());
        task.setDeadline(request.deadline());
        task.setStatus(CareTaskStatus.PENDING);
        task.setCreatedBy(createdBy);
        task.setUndoWindowExpiresAt(Instant.now().plus(UNDO_WINDOW));

        // Last step before the write: whichever of this and the patient's discharge gets the lock first, no task stays open.
        patientGate.lockForNewWork(request.patientId());
        careTaskRepository.save(task);
        wrote("CREATE", task);
        overdueScheduler.scheduleAfterCommit(task.getPublicId(), task.getDeadline());
        return toResponse(task);
    }

    /**
     * Undo — only within the window, only by the creator. Soft delete: status → RETRACTED,
     * row stays for audit, invisible to normal task-list queries from here on.
     */
    @Transactional
    public void retract(UUID publicId, UUID callerId) {
        CareTask task = lockOrThrow(publicId);

        if (!task.getCreatedBy().equals(callerId)) {
            throw new InvalidTaskStateException("Only the creating staff member may retract this task");
        }
        if (Instant.now().isAfter(task.getUndoWindowExpiresAt())) {
            throw new UndoWindowExpiredException("The undo window for this task has passed");
        }

        boolean hadGoneOverdue = task.getStatus() == CareTaskStatus.OVERDUE;
        task.setStatus(CareTaskStatus.RETRACTED);
        careTaskRepository.save(task);
        wrote("RETRACT", task);
        overdueScheduler.removeAfterCommit(task.getPublicId());
        if (hadGoneOverdue) publishTaskCancelled(task, callerId);
    }

    /**
     * Claim-by-acting: any nurse can move an unassigned PENDING task to IN_PROGRESS,
     * which sets assignedNurseId at that moment. If already assigned, only that nurse
     * may make this transition.
     */
    @Transactional
    public CareTaskResponse claimOrStart(UUID publicId, UUID nurseId) {
        CareTask task = lockOrThrow(publicId);

        // An OVERDUE task can still be claimed and worked (care must still be delivered); it stays OVERDUE.
        if (task.getStatus() != CareTaskStatus.PENDING && task.getStatus() != CareTaskStatus.OVERDUE) {
            throw new InvalidTaskStateException("Only a PENDING or OVERDUE task can be started — current state: " + task.getStatus());
        }

        if (task.getAssignedNurseId() == null) {
            task.setAssignedNurseId(nurseId); // claim
        } else if (!task.getAssignedNurseId().equals(nurseId)) {
            throw new TaskAlreadyClaimedException("This task is already assigned to a different nurse");
        }

        if (task.getStatus() == CareTaskStatus.PENDING) {
            task.setStatus(CareTaskStatus.IN_PROGRESS);
        }
        careTaskRepository.save(task);
        wrote("START", task);
        return toResponse(task);
    }

    @Transactional
    public CareTaskResponse complete(UUID publicId, UUID nurseId) {
        // Row lock, as the discharge cancellation and the overdue timer take: a completion racing a cancellation
        // either completes first or then sees CANCELLED and is refused; it never overwrites the cancellation.
        CareTask task = lockOrThrow(publicId);

        // OVERDUE completes too (late care is still recorded, and medication still publishes MEDICATION_ADMINISTERED).
        if (task.getStatus() != CareTaskStatus.IN_PROGRESS && task.getStatus() != CareTaskStatus.OVERDUE) {
            throw new InvalidTaskStateException("Only an IN_PROGRESS or OVERDUE task can be completed");
        }
        if (!nurseId.equals(task.getAssignedNurseId())) {
            throw new InvalidTaskStateException("Only the assigned nurse may complete this task");
        }

        boolean hadGoneOverdue = task.getStatus() == CareTaskStatus.OVERDUE; // an OVERDUE task stays OVERDUE until it ends
        task.setStatus(CareTaskStatus.COMPLETED);
        task.setCompletedAt(Instant.now());
        careTaskRepository.save(task);
        wrote("COMPLETE", task);
        overdueScheduler.removeAfterCommit(task.getPublicId());

        publishMedicationAdministeredIfApplicable(task, nurseId);
        if (hadGoneOverdue) {
            publishOverdueTaskEnded(task, "TASK_COMPLETED", "task-completed-", "completedBy", nurseId, task.getCompletedAt());
        }

        return toResponse(task);
    }

    // Only for a task that had gone OVERDUE (its alert may still be open): consumers stop escalating it. Ids only, so a
    // cancellation's free-text reason is left out.
    private void publishOverdueTaskEnded(CareTask task, String eventType, String keyPrefix, String actorField, UUID actor, Instant at) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("taskPublicId", task.getPublicId().toString());
            payload.put("patientId", task.getPatientId().toString());
            payload.put("wardId", task.getWardId() != null ? task.getWardId().toString() : null);
            payload.put(actorField, actor.toString());
            payload.put("occurredAt", at.toString());

            OutboxEvent event = new OutboxEvent();
            event.setIdempotencyKey(keyPrefix + task.getId());
            event.setEventType(eventType);
            event.setStatus(OutboxStatus.PENDING);
            event.setPayload(objectMapper.writeValueAsString(payload));
            event.setAttempts(0);
            event.setNextRetryAt(Instant.now());
            outboxEventRepository.save(event);
        } catch (Exception e) {
            log.error("Failed to build {} outbox event: {}", eventType, e.getMessage(), e);
        }
    }

    private void publishTaskCancelled(CareTask task, UUID cancelledBy) {
        publishOverdueTaskEnded(task, "TASK_CANCELLED", "task-cancelled-", "cancelledBy", cancelledBy, Instant.now());
    }

    private void publishMedicationAdministeredIfApplicable(CareTask task, UUID administeredBy) {
        medicationRule.medicationDetails(task).ifPresent(details -> {
            try {
                Map<String, Object> payload = new HashMap<>();
                payload.put("patientId", task.getPatientId().toString());
                payload.put("careTaskId", task.getId().toString()); // deprecated: internal id
                payload.put("careTaskPublicId", task.getPublicId().toString());
                payload.put("prescribedBy", task.getCreatedBy().toString()); // the doctor who ordered it
                payload.put("drugName", details.getDrugName());
                payload.put("administeredBy", administeredBy.toString());
                payload.put("wardId", task.getWardId() != null ? task.getWardId().toString() : null);
                payload.put("occurredAt", task.getCompletedAt().toString());

                OutboxEvent event = new OutboxEvent();
                event.setIdempotencyKey("medication-administered-" + task.getId());
                event.setEventType("MEDICATION_ADMINISTERED");
                event.setStatus(OutboxStatus.PENDING);
                event.setPayload(objectMapper.writeValueAsString(payload));
                event.setAttempts(0);
                event.setNextRetryAt(Instant.now());
                outboxEventRepository.save(event);
            } catch (Exception e) {
                log.error("Failed to build MEDICATION_ADMINISTERED outbox event: {}", e.getMessage(), e);
            }
        });
    }

    @Transactional
    public CareTaskResponse cancel(UUID publicId, UUID callerId, CancelCareTaskRequest request) {
        CareTask task = lockOrThrow(publicId);

        boolean isCreatorOrAssigned = callerId.equals(task.getCreatedBy())
                || callerId.equals(task.getAssignedNurseId());
        if (!isCreatorOrAssigned) {
            throw new InvalidTaskStateException("Only the creator or assigned nurse may cancel this task");
        }
        if (task.getStatus() == CareTaskStatus.COMPLETED || task.getStatus() == CareTaskStatus.CANCELLED) {
            throw new InvalidTaskStateException("Cannot cancel a task in state " + task.getStatus());
        }

        boolean hadGoneOverdue = task.getStatus() == CareTaskStatus.OVERDUE;
        task.setStatus(CareTaskStatus.CANCELLED);
        task.setCancelledBy(callerId);
        task.setCancellationReason(request.reason());
        careTaskRepository.save(task);
        wrote("CANCEL", task);
        overdueScheduler.removeAfterCommit(task.getPublicId());
        if (hadGoneOverdue) publishTaskCancelled(task, callerId);
        return toResponse(task);
    }

    /**
     * A nurse's legal right to refuse an unsafe order. Only the assigned nurse, only for
     * a DOCTOR_ORDER task — refusing your own NURSING_CARE_PLAN task is just cancellation.
     */
    @Transactional
    public CareTaskResponse refuse(UUID publicId, UUID nurseId, RefuseCareTaskRequest request) {
        CareTask task = lockOrThrow(publicId);

        if (task.getOrigin() != CareTaskOrigin.DOCTOR_ORDER) {
            throw new InvalidRefusalException("Only a DOCTOR_ORDER task can be refused — cancel it instead");
        }
        if (!nurseId.equals(task.getAssignedNurseId())) {
            throw new InvalidRefusalException("Only the assigned nurse may refuse this task");
        }
        if (task.getStatus() != CareTaskStatus.PENDING && task.getStatus() != CareTaskStatus.IN_PROGRESS) {
            throw new InvalidTaskStateException("Cannot refuse a task in state " + task.getStatus());
        }

        task.setStatus(CareTaskStatus.REFUSED);
        task.setRefusedBy(nurseId);
        task.setRefusalReason(request.reason());
        task.setRefusedAt(Instant.now());
        careTaskRepository.save(task);
        wrote("REFUSE", task);
        overdueScheduler.removeAfterCommit(task.getPublicId());

        // TODO: route through the Alert mechanism (§7.3-style guaranteed-acknowledgement pattern)
        // to notify the ordering doctor — parked, same as PATIENT_EMERGENCY_DECLARED notification hooks

        return toResponse(task);
    }

    @Transactional
    public CareTaskResponse getByPublicId(UUID publicId) {
        return toResponse(findOrThrow(publicId));
    }

    private void wrote(String action, CareTask task) {
        access.wrote(action, "CARE_TASK", task.getPublicId(), task.getPatientId());
    }

    // Whose task it is, before it is opened. 404 for an unknown task.
    public UUID patientOf(UUID publicId) {
        return careTaskRepository.findPatientIdByPublicId(publicId)
                .orElseThrow(() -> new CareTaskNotFoundException("No care task with that public id"));
    }

    // Every status change starts here. It locks one task row only, and reads it only then.
    private CareTask lockOrThrow(UUID publicId) {
        return careTaskRepository.findForUpdateByPublicId(publicId)
                .orElseThrow(() -> new CareTaskNotFoundException("No care task with that public id"));
    }

    private CareTask findOrThrow(UUID publicId) {
        return careTaskRepository.findByPublicId(publicId)
                .orElseThrow(() -> new CareTaskNotFoundException("No care task with that public id"));
    }

    public CareTaskResponse toResponse(CareTask task) {
        return new CareTaskResponse(
                task.getPublicId(), task.getPatientId(), task.getType().getName(),
                task.getPriority(), task.getOrigin(), task.getCarePlanId(),
                task.getAssignedNurseId(), task.getWindowStart(), task.getDeadline(),
                task.getStatus(), task.getCreatedBy(), task.getUndoWindowExpiresAt(),
                task.getCarePlanPublicId(), task.getWardId(), task.getCreatedAt(), task.getCompletedAt(),
                CareTaskQueryService.isOverdueDerived(task, Instant.now()), task.getType().getId(),
                PriorityLevel.fromInt(task.getPriority()), task.getOverdueAt(), task.getCancellationReason()
        );
    }
}