package com.dayo.careround.caretaskservice.audit;

import java.time.Instant;
import java.util.UUID;

/** addedSeq and addedAt are null while the entry still waits to be added to the chain. */
public record AuditMissedResponse(UUID id, Instant occurredAt, UUID actorId, String actorRole, String action, String resourceType, UUID resourceId,
                                  UUID patientId, UUID wardContext, boolean outOfWard, boolean wardUnknown, String reason, String cause,
                                  Instant addedAt, Long addedSeq) {

    static AuditMissedResponse of(AuditMissedEntry m) {
        return new AuditMissedResponse(m.getId(), m.getOccurredAt(), m.getActorId(), m.getActorRole(), m.getAction(), m.getResourceType(), m.getResourceId(),
                m.getPatientId(), m.getWardContext(), m.getWardCheck() == WardCheck.OUT_OF_WARD, m.getWardCheck() == WardCheck.WARD_UNKNOWN,
                m.getReason(), m.getCause(), m.getAddedAt(), m.getAddedSeq());
    }
}
