package com.dayo.careround.caretaskservice.dto.response;

import com.dayo.careround.caretaskservice.data.models.MedicationDetails;
import com.dayo.careround.caretaskservice.data.models.enums.MedicationRoute;
import com.dayo.careround.caretaskservice.data.models.enums.MedicationUnit;

import java.math.BigDecimal;

public record OrderedMedicine(String drugName, BigDecimal amount, MedicationUnit unit, MedicationRoute route, String frequency, String instructions) {

    public static OrderedMedicine of(MedicationDetails d) {
        return d == null ? null : new OrderedMedicine(d.getDrugName(), d.getAmount(), d.getUnit(), d.getRoute(), d.getFrequency(), d.getInstructions());
    }
}
