package com.dayo.careround.caretaskservice.audit;

import java.time.Instant;
import java.util.UUID;

public record AuditEntryResponse(long seq, Instant timestamp, UUID actorId, String actorRole, String action, String resourceType, UUID resourceId,
                                 UUID patientId, UUID wardContext, boolean outOfWard, boolean wardUnknown, String reason,
                                 boolean late, Instant occurredAt) {
    static AuditEntryResponse of(AuditEntry e) {
        return new AuditEntryResponse(e.getSeq(), e.getTimestamp(), e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(), e.getResourceId(),
                e.getPatientId(), e.getWardContext(), e.getWardCheck() == WardCheck.OUT_OF_WARD, e.getWardCheck() == WardCheck.WARD_UNKNOWN, e.getReason(),
                e.getOccurredAt() != null, e.getOccurredAt() != null ? e.getOccurredAt() : e.getTimestamp());
    }
}
