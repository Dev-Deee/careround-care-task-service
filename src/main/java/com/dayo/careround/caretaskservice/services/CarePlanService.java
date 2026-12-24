package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.models.CareProtocol;
import com.dayo.careround.caretaskservice.data.repositories.CarePlanRepository;
import com.dayo.careround.caretaskservice.data.repositories.CareProtocolRepository;
import com.dayo.careround.caretaskservice.dto.request.CreateCarePlanRequest;
import com.dayo.careround.caretaskservice.dto.response.CarePlanResponse;
import com.dayo.careround.caretaskservice.exception.CarePlanNotFoundException;
import com.dayo.careround.caretaskservice.exception.CareProtocolNotFoundException;
import jakarta.transaction.Transactional;
import com.dayo.careround.caretaskservice.exception.InvalidTaskOriginException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class CarePlanService {

    private final CarePlanTaskGenerator generator;
    private final PatientGate patientGate;

    private final CarePlanRepository carePlanRepository;
    private final CareProtocolRepository careProtocolRepository;
    private final PatientLookupClient patientLookupClient;
    private final PatientAccess access;

    @Transactional
    public CarePlanResponse create(UUID createdBy, String creatorRole, CreateCarePlanRequest request) {
        CareProtocol protocol = careProtocolRepository.findById(request.protocolId())
                .orElseThrow(() -> new CareProtocolNotFoundException("No care protocol with that id"));

        // Generated tasks take their origin from the task type. A nurse-created plan must only generate
        // NURSING_CARE_PLAN tasks (FR-2.9/FR-11.1), so a protocol whose task type needs a doctor's order can only be
        // started by a doctor - the same rule as creating such a task by hand.
        if (protocol.getTaskType().isRequiresDoctorOrder() && !"DOCTOR".equals(creatorRole)) {
            throw new InvalidTaskOriginException(
                    "This protocol's task type requires a doctor's order - only a doctor may start this care plan");
        }

        // unknown patient 404, discharged 409, patient-service down 503
        UUID wardId = patientLookupClient.wardOf(request.patientId());
        patientGate.lockForNewWork(request.patientId());

        CarePlan plan = new CarePlan();
        plan.setPatientId(request.patientId());
        plan.setProtocol(protocol);
        plan.setCadence(protocol.getCadence());
        plan.setIntervalHours(protocol.getIntervalHours());
        plan.setActive(true);
        plan.setCreatedBy(createdBy);

        carePlanRepository.save(plan);
        access.wrote("CREATE", "CARE_PLAN", plan.getPublicId(), plan.getPatientId());
        generator.generate(plan, wardId);

        return toResponse(plan);
    }

    /**
     * Scheduled sweep — for every active CarePlan whose latest task's deadline has passed, generates the next occurrence.
     * Each plan runs in its own transaction: one that fails is logged and the others still run.
     */
    public void generateDueTasks() {
        for (UUID planId : carePlanRepository.findActiveIds()) {
            try {
                generator.generateIfDue(planId);
            } catch (RuntimeException e) {
                log.error("Care plan {}: could not generate its next task, will retry on the next sweep: {}", planId, e.toString());
            }
        }
    }

    @Transactional
    public CarePlanResponse deactivate(UUID publicId) {
        CarePlan plan = carePlanRepository.findByPublicId(publicId)
                .orElseThrow(() -> new CarePlanNotFoundException("No care plan with that public id"));
        plan.setActive(false);
        carePlanRepository.save(plan);
        access.wrote("DEACTIVATE", "CARE_PLAN", publicId, plan.getPatientId());
        return toResponse(plan);
    }

    // Whose plan it is, before it is opened. 404 for an unknown plan.
    public UUID patientOf(UUID publicId) {
        return carePlanRepository.findPatientIdByPublicId(publicId)
                .orElseThrow(() -> new CarePlanNotFoundException("No care plan with that public id"));
    }

    @Transactional
    public CarePlanResponse getByPublicId(UUID publicId) {
        return toResponse(carePlanRepository.findByPublicId(publicId)
                .orElseThrow(() -> new CarePlanNotFoundException("No care plan with that public id")));
    }

    private CarePlanResponse toResponse(CarePlan plan) {
        return new CarePlanResponse(
                plan.getPublicId(), plan.getPatientId(), plan.getProtocol().getName(),
                plan.getCadence(), plan.getIntervalHours(), plan.isActive()
        );
    }
}