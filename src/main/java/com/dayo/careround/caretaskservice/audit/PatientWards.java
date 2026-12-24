package com.dayo.careround.caretaskservice.audit;

import java.util.Map;
import com.dayo.careround.patientservice.grpc.PatientCensusServiceGrpc;
import com.dayo.careround.patientservice.grpc.PatientExistsRequest;
import com.dayo.careround.patientservice.grpc.PatientExistsResponse;
import io.grpc.StatusRuntimeException;
import lombok.extern.slf4j.Slf4j;
import net.devh.boot.grpc.client.inject.GrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** The ward an access is judged by: the patient's own, or the one they were discharged from. */
@Slf4j
@Component
public class PatientWards {

    @GrpcClient("patient-service")
    private PatientCensusServiceGrpc.PatientCensusServiceBlockingStub patientStub;

    // Short: when patient-service hangs, every request waits this long before it goes on as "ward unknown".
    @Value("${app.audit.ward-lookup-ms:2000}")
    private long deadlineMs;

    /** Looks up the wards still missing. After one without an answer the rest stay unknown: nobody waits two seconds per patient. */
    public void complete(Map<UUID, UUID> wards) {
        for (var entry : wards.entrySet()) {
            if (entry.getValue() != null) continue;
            UUID ward = wardOf(entry.getKey());
            if (ward == null) return;
            entry.setValue(ward);
        }
    }

    /** Null when it cannot be found out. Care does not wait for the audit: the access is then allowed, and flagged. */
    public UUID wardOf(UUID patientId) {
        try {
            PatientExistsResponse patient = patientStub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
                    .patientExists(PatientExistsRequest.newBuilder().setPatientId(patientId.toString()).build());
            String ward = patient.getLastWardId().isEmpty() ? patient.getWardId() : patient.getLastWardId(); // the second: a patient-service from before 11b
            return ward.isEmpty() ? null : UUID.fromString(ward);
        } catch (StatusRuntimeException e) {
            log.warn("The ward of patient {} is unknown: patient-service did not answer ({})", patientId, e.getStatus().getCode());
            return null;
        }
    }
}
