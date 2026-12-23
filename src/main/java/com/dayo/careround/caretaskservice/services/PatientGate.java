package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.DischargedPatient;
import com.dayo.careround.caretaskservice.data.repositories.DischargedPatientRepository;
import com.dayo.careround.caretaskservice.exception.PatientDischargedException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Creating a task or care plan and handling a discharge take the same lock for the patient, so one always sees the other:
 * the discharge cancels what was saved first, or the save is refused. The lock comes before any care-plan or task row
 * lock and is never held during a call to another service.
 */
@Component
@RequiredArgsConstructor
@Transactional(propagation = Propagation.MANDATORY)
public class PatientGate {

    private final DischargedPatientRepository discharged;

    public boolean lockAndCheckDischarged(UUID patientId) {
        discharged.lockPatient(patientId);
        return discharged.countDischarged(patientId) > 0;
    }

    public void lockForNewWork(UUID patientId) {
        if (lockAndCheckDischarged(patientId)) {
            throw new PatientDischargedException("This patient has been discharged: no new task or care plan can be created");
        }
    }

    public void lockAndRecordDischarge(UUID patientId, Instant dischargedAt) {
        if (!lockAndCheckDischarged(patientId)) {
            discharged.saveAndFlush(new DischargedPatient(patientId, dischargedAt));
        }
    }
}
