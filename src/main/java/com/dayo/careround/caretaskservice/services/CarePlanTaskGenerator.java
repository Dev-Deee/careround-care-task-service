package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.repositories.CarePlanRepository;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import com.dayo.careround.caretaskservice.exception.PatientDischargedException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** Creates a care plan's tasks: the first one with the plan, the next ones from the timed job, one transaction per plan. */
@Slf4j
@Service
@RequiredArgsConstructor
public class CarePlanTaskGenerator {

    private final CarePlanRepository carePlanRepository;
    private final CareTaskRepository careTaskRepository;
    private final PatientLookupClient patientLookupClient;
    private final PatientGate patientGate;
    private final OverdueScheduler overdueScheduler;
    private final PatientAccess access;

    // Returns true if a task was created. patient-service is asked first; then patient lock, plan lock, fresh checks.
    @Transactional
    public boolean generateIfDue(UUID planId) {
        UUID patientId = carePlanRepository.findPatientIdById(planId).orElse(null);
        if (patientId == null || !isDue(planId)) return false;

        UUID wardId = null;
        try {
            wardId = patientLookupClient.wardOf(patientId);
        } catch (PatientDischargedException e) {
            return false; // the discharge event will deactivate the plan
        } catch (RuntimeException e) {
            // Best effort: a lookup failure must not stop the schedule. A discharge already handled is still seen below.
            log.warn("Could not resolve ward for patient {} while generating a care-plan task: {}", patientId, e.getMessage());
        }

        if (patientGate.lockAndCheckDischarged(patientId)) return false;
        CarePlan plan = carePlanRepository.findForUpdateById(planId).orElse(null);
        if (plan == null || !plan.isActive() || !isDue(planId)) return false;
        generate(plan, wardId);
        return true;
    }

    private boolean isDue(UUID planId) {
        return careTaskRepository.findLatestDeadline(planId).map(d -> Instant.now().isAfter(d)).orElse(true);
    }

    /**
     * Saves the next CareTask of the plan. The caller holds the patient lock.
     * createdBy is always the plan's own creator — accurate, since creation and
     * activation are the same event in this design; every auto-generated task
     * traces back to the real clinician whose standing order is driving it.
     */
    @Transactional
    public void generate(CarePlan plan, UUID wardId) {
        CareTask task = new CareTask();
        task.setPatientId(plan.getPatientId());
        task.setWardId(wardId);
        task.setType(plan.getProtocol().getTaskType());
        task.setPriority(plan.getProtocol().getTaskType().getDefaultPriority());
        task.setOrigin(plan.getProtocol().getTaskType().isRequiresDoctorOrder()
                ? CareTaskOrigin.DOCTOR_ORDER
                : CareTaskOrigin.NURSING_CARE_PLAN);
        task.setCarePlanId(plan.getId());
        task.setCarePlanPublicId(plan.getPublicId());
        task.setWindowStart(Instant.now());
        task.setDeadline(Instant.now().plus(Duration.ofHours(plan.getIntervalHours())));
        task.setStatus(CareTaskStatus.PENDING);
        task.setCreatedBy(plan.getCreatedBy());
        task.setUndoWindowExpiresAt(Instant.now().plusSeconds(10));

        careTaskRepository.save(task);
        access.wrote("CREATE", "CARE_TASK", task.getPublicId(), task.getPatientId());
        overdueScheduler.scheduleAfterCommit(task.getPublicId(), task.getDeadline());
    }
}
