package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import java.time.Instant;
import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.repositories.CarePlanRepository;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * PATIENT_DISCHARGED: the patient's active care plans are deactivated (no more generated tasks), and every task still owed (PENDING, IN_PROGRESS, OVERDUE) is cancelled by the system with reason
 * PATIENT_DISCHARGED. COMPLETED and other ended tasks are left alone. Writes no outbox event (no TASK_COMPLETED, no
 * MEDICATION_ADMINISTERED). Each cancelled task's timer is dropped after commit; a timer that fires anyway finds the
 * task CANCELLED and does nothing (OverdueProcessor). A redelivery finds nothing to cancel.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DischargeTaskCanceller {

    public static final UUID SYSTEM_ACTOR = new UUID(0L, 0L); // same as notification-service's Escalation.SYSTEM
    public static final String REASON = "PATIENT_DISCHARGED";
    static final List<CareTaskStatus> OPEN = List.of(CareTaskStatus.PENDING, CareTaskStatus.IN_PROGRESS, CareTaskStatus.OVERDUE);

    private final CareTaskRepository careTaskRepository;
    private final CarePlanRepository carePlanRepository;
    private final OverdueScheduler overdueScheduler;
    private final PatientGate patientGate;
    private final PatientAccess access;

    public record Result(int plansDeactivated, int tasksCancelled) {}

    // One transaction: patient lock, record the discharge, then plans, then tasks. A crash leaves all of it or none.
    @Transactional
    public Result discharge(UUID patientId, Instant dischargedAt) {
        patientGate.lockAndRecordDischarge(patientId, dischargedAt);
        return new Result(deactivatePlansForDischarge(patientId), cancelForDischarge(patientId));
    }

    // Plans first, so the care-plan sweep generates nothing new for the patient once this commits.
    int deactivatePlansForDischarge(UUID patientId) {
        List<CarePlan> plans = carePlanRepository.lockActiveByPatientId(patientId);
        for (CarePlan plan : plans) {
            plan.setActive(false);
            carePlanRepository.save(plan);
            access.wrote("DEACTIVATE", "CARE_PLAN", plan.getPublicId(), patientId);
            log.info("AUDIT care plan {} deactivated by SYSTEM: {}", plan.getPublicId(), REASON);
        }
        return plans.size();
    }

    int cancelForDischarge(UUID patientId) {
        List<CareTask> open = careTaskRepository.lockByPatientIdAndStatusIn(patientId, OPEN);
        for (CareTask task : open) {
            CareTaskStatus was = task.getStatus();
            task.setStatus(CareTaskStatus.CANCELLED);
            task.setCancelledBy(SYSTEM_ACTOR);
            task.setCancellationReason(REASON);
            task.setCancelledAt(Instant.now());
            careTaskRepository.save(task);
            access.wrote("CANCEL", "CARE_TASK", task.getPublicId(), patientId);
            overdueScheduler.removeAfterCommit(task.getPublicId());
            log.info("AUDIT task {} cancelled by SYSTEM: {} (was {})", task.getPublicId(), REASON, was);
        }
        return open.size();
    }
}
