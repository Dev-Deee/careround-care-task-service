package com.dayo.careround.caretaskservice.dto.request;

import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.time.Instant;
import java.util.UUID;

/** One order with its medicine. The same idempotencyKey sent again answers with the first order and makes no second one. */
public record OrderMedicineRequest(
        @NotNull UUID idempotencyKey,
        @NotNull UUID patientId,
        @NotNull UUID taskTypeId,
        PriorityLevel priorityLevel, // left out: the task type's default
        UUID assignedNurseId,
        @NotNull Instant windowStart,
        @NotNull Instant deadline,
        @NotNull @Valid AttachMedicationDetailsRequest medication
) {}
