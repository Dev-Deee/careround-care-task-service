package com.dayo.careround.caretaskservice.dto.request;

import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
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
) {
    /** Everything that was asked for, as one value. Times to the microsecond, as they are stored; 0.50 and 0.5 are the same dose. */
    public String fingerprint() {
        String all = String.join("\u001f", patientId.toString(), taskTypeId.toString(), String.valueOf(priorityLevel), String.valueOf(assignedNurseId),
                windowStart.truncatedTo(ChronoUnit.MICROS).toString(), deadline.truncatedTo(ChronoUnit.MICROS).toString(),
                medication.drugName(), medication.amount().stripTrailingZeros().toPlainString(), medication.unit().name(), medication.route().name(),
                medication.frequency(), String.valueOf(medication.instructions()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(all.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
