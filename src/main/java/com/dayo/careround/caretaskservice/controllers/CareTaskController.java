package com.dayo.careround.caretaskservice.controllers;

import com.dayo.careround.caretaskservice.services.TaskMoveService;
import com.dayo.careround.caretaskservice.dto.request.OrderMedicineRequest;
import com.dayo.careround.caretaskservice.dto.request.MoveCareTaskRequest;
import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.audit.PatientWards;
import java.util.LinkedHashMap;
import java.util.Map;
import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import com.dayo.careround.caretaskservice.dto.request.CancelCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.CreateCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.RefuseCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.response.CareTaskResponse;
import com.dayo.careround.caretaskservice.security.CareRoundPrincipal;
import com.dayo.careround.caretaskservice.services.CareTaskService;
import jakarta.validation.Valid;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.dto.response.CareTaskStatsResponse;
import com.dayo.careround.caretaskservice.dto.response.MedicationLogEntryResponse;
import com.dayo.careround.caretaskservice.grpc.ChargeVerificationClient;
import org.springframework.security.access.AccessDeniedException;
import java.time.Instant;
import com.dayo.careround.caretaskservice.dto.response.PageResponse;
import com.dayo.careround.caretaskservice.exception.BadRequestException;
import com.dayo.careround.caretaskservice.services.CareTaskQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/care-tasks")
@RequiredArgsConstructor
public class CareTaskController {

    private final CareTaskService careTaskService;
    private final CareTaskQueryService careTaskQueryService;
    private final ChargeVerificationClient chargeVerificationClient;
    private final TaskMoveService taskMoveService;
    private final PatientAccess access;
    private final PatientWards wards;

    private UUID open(UUID patientId) {
        access.open(patientId, wards.wardOf(patientId));
        return patientId;
    }

    // Ward supervision aggregate: ADMIN, or the ward's active charge nurse (checked live with ward-service; 503 if it
    // cannot be reached). Everyone else 403. from/to are ISO instants; default window now - 24h .. now + 24h.
    @GetMapping("/stats")
    @PreAuthorize("hasRole('ADMIN') or hasRole('NURSE')")
    public ResponseEntity<CareTaskStatsResponse> stats(
            @RequestParam UUID wardId,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        if (!"ADMIN".equals(principal.role()) && !chargeVerificationClient.isActiveChargeNurse(wardId, principal.userId())) {
            throw new AccessDeniedException("Only the ward's active charge nurse or an admin can view ward task stats");
        }
        return ResponseEntity.ok(careTaskQueryService.stats(wardId, from, to));
    }

    // Filtered, paged task list. At least one of wardId, patientId, assignedNurseId or mine=true is required.
    // mine=true means "assigned to me" (the caller's id). Sorted by deadline, then createdAt; size 20, max 100.
    // RETRACTED tasks only with status=RETRACTED. overdueDerived=true: deadline passed while PENDING/IN_PROGRESS.
    @GetMapping
    public ResponseEntity<PageResponse<CareTaskResponse>> list(
            @RequestParam(required = false) UUID wardId,
            @RequestParam(required = false) UUID patientId,
            @RequestParam(required = false) UUID assignedNurseId,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "false") boolean unassigned,
            @RequestParam(required = false) CareTaskStatus status,
            @RequestParam(required = false) Integer priority, // deprecated: use priorityLevel
            @RequestParam(required = false) PriorityLevel priorityLevel,
            @RequestParam(defaultValue = "false") boolean overdueDerived,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        if (mine && assignedNurseId != null && !assignedNurseId.equals(principal.userId())) {
            throw new BadRequestException("mine=true cannot be combined with another assignedNurseId");
        }
        UUID nurse = mine ? principal.userId() : assignedNurseId;
        var filter = new CareTaskQueryService.Filter(wardId, patientId, nurse, unassigned, status, priority, overdueDerived,
                priorityLevel);
        if (patientId != null) {
            access.read("CARE_TASK", null, open(patientId));
        } else if (wardId != null) {
            access.readWard("CARE_TASK", wardId);
        }
        PageResponse<CareTaskResponse> found = careTaskQueryService.list(filter, page, size, careTaskService::toResponse);
        if (patientId == null && wardId == null) { // a nurse's tasks, possibly of several wards
            Map<UUID, UUID> patients = new LinkedHashMap<>();
            found.items().forEach(t -> patients.put(t.patientId(), t.wardId()));
            wards.complete(patients); // a task made while patient-service was away has no ward
            // One's own list is never held back, or a nurse could miss a task somebody gave them. It is flagged all the same.
            patients.forEach(principal.userId().equals(nurse) ? access::openWithoutReason : access::open);
            patients.keySet().forEach(p -> access.read("CARE_TASK", null, p));
        }
        return ResponseEntity.ok(found);
    }

    @PostMapping
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> create(
            @Valid @RequestBody CreateCareTaskRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(request.patientId());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(careTaskService.create(principal.userId(), principal.role(), request));
    }

    // The task and its medicine in one request. 201 for a new order, 200 with the first order when the key was used already.
    @PostMapping("/medication-orders")
    @PreAuthorize("hasRole('DOCTOR')")
    public ResponseEntity<CareTaskResponse> orderMedicine(
            @Valid @RequestBody OrderMedicineRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(request.patientId());
        CareTaskService.Ordered ordered = careTaskService.orderMedicine(principal.userId(), request);
        return ResponseEntity.status(ordered.created() ? HttpStatus.CREATED : HttpStatus.OK).body(ordered.order());
    }

    // The ward's charge nurse gives a task to another nurse who is clocked in there (FR-2.5).
    @PostMapping("/{publicId}/move")
    @PreAuthorize("hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> move(
            @PathVariable UUID publicId,
            @Valid @RequestBody MoveCareTaskRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        UUID patientId = careTaskService.patientOf(publicId);
        UUID ward = wards.wardOf(patientId);
        access.open(patientId, ward);
        return ResponseEntity.ok(taskMoveService.move(publicId, ward, request.nurseId(), principal.userId()));
    }

    // Prescriber view (FR-12.4): the calling doctor's own medication orders for a patient, with administration status.
    @GetMapping("/medication-log")
    @PreAuthorize("hasRole('DOCTOR')")
    public ResponseEntity<PageResponse<MedicationLogEntryResponse>> medicationLog(
            @RequestParam UUID patientId,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        access.read("MEDICATION_LOG", null, open(patientId));
        return ResponseEntity.ok(careTaskQueryService.medicationLog(patientId, principal.userId(), page, size));
    }

    @GetMapping("/{publicId}")
    public ResponseEntity<CareTaskResponse> getByPublicId(@PathVariable UUID publicId) {
        access.read("CARE_TASK", publicId, open(careTaskService.patientOf(publicId)));
        return ResponseEntity.ok(careTaskService.getByPublicId(publicId));
    }

    @DeleteMapping("/{publicId}")
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE')")
    public ResponseEntity<Void> retract(
            @PathVariable UUID publicId,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(careTaskService.patientOf(publicId));
        careTaskService.retract(publicId, principal.userId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{publicId}/start")
    @PreAuthorize("hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> claimOrStart(
            @PathVariable UUID publicId,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(careTaskService.patientOf(publicId));
        return ResponseEntity.ok(careTaskService.claimOrStart(publicId, principal.userId()));
    }

    @PostMapping("/{publicId}/complete")
    @PreAuthorize("hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> complete(
            @PathVariable UUID publicId,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(careTaskService.patientOf(publicId));
        return ResponseEntity.ok(careTaskService.complete(publicId, principal.userId()));
    }

    @PostMapping("/{publicId}/cancel")
    @PreAuthorize("hasRole('DOCTOR') or hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> cancel(
            @PathVariable UUID publicId,
            @Valid @RequestBody CancelCareTaskRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        UUID patientId = careTaskService.patientOf(publicId);
        UUID ward = wards.wardOf(patientId);
        access.open(patientId, ward);
        UUID known = ward == null ? careTaskService.storedWardOf(publicId) : ward; // an unsafe order can be stopped during an outage too
        boolean doctorOfTheWard = "DOCTOR".equals(principal.role()) && known != null && known.equals(principal.assignedWardId());
        return ResponseEntity.ok(careTaskService.cancel(publicId, principal.userId(), doctorOfTheWard, request));
    }

    @PostMapping("/{publicId}/refuse")
    @PreAuthorize("hasRole('NURSE')")
    public ResponseEntity<CareTaskResponse> refuse(
            @PathVariable UUID publicId,
            @Valid @RequestBody RefuseCareTaskRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(careTaskService.patientOf(publicId));
        return ResponseEntity.ok(careTaskService.refuse(publicId, principal.userId(), request));
    }
}