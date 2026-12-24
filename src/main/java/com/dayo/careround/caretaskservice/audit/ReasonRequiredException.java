package com.dayo.careround.caretaskservice.audit;

/** 403 with the code REASON_REQUIRED: the client asks for a reason and repeats the request with it. */
public class ReasonRequiredException extends RuntimeException {
    public ReasonRequiredException() {
        super("This patient is not in your ward. State why you need access in the " + PatientAccess.HEADER + " header (5 to 500 characters)");
    }
}
