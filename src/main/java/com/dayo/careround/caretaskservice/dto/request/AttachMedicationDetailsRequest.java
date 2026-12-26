package com.dayo.careround.caretaskservice.dto.request;

import jakarta.validation.constraints.Size;
import com.dayo.careround.caretaskservice.data.models.enums.MedicationRoute;
import com.dayo.careround.caretaskservice.data.models.enums.MedicationUnit;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;

public record AttachMedicationDetailsRequest(
        @NotBlank @Size(max = 255) String drugName,
        @NotNull @Positive @Digits(integer = 9, fraction = 4) BigDecimal amount,
        @NotNull MedicationUnit unit,
        @NotNull MedicationRoute route,
        @NotBlank @Size(max = 255) String frequency,
        @Size(max = 255) String instructions
) {}