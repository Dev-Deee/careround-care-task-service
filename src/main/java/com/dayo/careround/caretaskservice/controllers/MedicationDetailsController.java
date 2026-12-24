package com.dayo.careround.caretaskservice.controllers;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.audit.PatientWards;
import com.dayo.careround.caretaskservice.services.CareTaskService;
import com.dayo.careround.caretaskservice.dto.request.AttachMedicationDetailsRequest;
import com.dayo.careround.caretaskservice.dto.response.MedicationDetailsResponse;
import com.dayo.careround.caretaskservice.services.MedicationDetailsService;
import jakarta.validation.Valid;
import com.dayo.careround.caretaskservice.security.CareRoundPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/care-tasks/{careTaskId}/medication-details")
@RequiredArgsConstructor
public class MedicationDetailsController {

    private final MedicationDetailsService medicationDetailsService;
    private final CareTaskService careTaskService;
    private final PatientAccess access;
    private final PatientWards wards;

    private UUID open(UUID careTaskId) {
        UUID patientId = careTaskService.patientOf(careTaskId);
        access.open(patientId, wards.wardOf(patientId));
        return patientId;
    }

    @PostMapping
    @PreAuthorize("hasRole('DOCTOR')")
    public ResponseEntity<MedicationDetailsResponse> attach(
            @PathVariable UUID careTaskId,
            @Valid @RequestBody AttachMedicationDetailsRequest request,
            @AuthenticationPrincipal CareRoundPrincipal principal) {
        open(careTaskId);
        return ResponseEntity.status(HttpStatus.CREATED).body(medicationDetailsService.attach(careTaskId, principal.userId(), request));
    }

    @GetMapping
    public ResponseEntity<MedicationDetailsResponse> getByCareTask(@PathVariable UUID careTaskId) {
        access.read("MEDICATION_DETAILS", careTaskId, open(careTaskId));
        return ResponseEntity.ok(medicationDetailsService.getByCareTask(careTaskId));
    }
}