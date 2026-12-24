package com.dayo.careround.caretaskservice.audit;

/** Whether the caller belongs to the patient's ward. OUT_OF_WARD and WARD_UNKNOWN are on the admins' review list. */
public enum WardCheck {
    IN_WARD, OUT_OF_WARD, WARD_UNKNOWN, SYSTEM;

    public boolean flagged() {
        return this == OUT_OF_WARD || this == WARD_UNKNOWN;
    }
}
