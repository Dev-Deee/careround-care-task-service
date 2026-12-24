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

    /** Looks up the wards still missing. When patient-service fails, or after five seconds in all, the rest stay unknown: nobody waits per patient. */
    public void complete(Map<UUID, UUID> wards) {
        long begin = System.nanoTime();
        for (var entry : wards.entrySet()) {
            if (entry.getValue() != null) continue;
            if (System.nanoTime() - begin > TimeUnit.SECONDS.toNanos(5)) return;
            try {
                entry.setValue(ask(entry.getKey()));
            } catch (StatusRuntimeException e) {
                unknown(entry.getKey(), e);
                return;
            }
        }
    }

    /** Null when it cannot be found out. Care does not wait for the audit: the access is then allowed, and flagged. */
    public UUID wardOf(UUID patientId) {
        try {
            return ask(patientId);
        } catch (StatusRuntimeException e) {
            unknown(patientId, e);
            return null;
        }
    }

    // Null when patient-service does not know the patient or their ward.
    UUID ask(UUID patientId) {
        PatientExistsResponse patient = patientStub.withDeadlineAfter(deadlineMs, TimeUnit.MILLISECONDS)
                .patientExists(PatientExistsRequest.newBuilder().setPatientId(patientId.toString()).build());
        String ward = patient.getLastWardId().isEmpty() ? patient.getWardId() : patient.getLastWardId(); // the second: a patient-service from before 11b
        return ward.isEmpty() ? null : UUID.fromString(ward);
    }

    private static void unknown(UUID patientId, StatusRuntimeException e) {
        log.warn("The ward of patient {} is unknown: patient-service did not answer ({})", patientId, e.getStatus().getCode());
    }
}
