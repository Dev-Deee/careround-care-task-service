package com.dayo.careround.caretaskservice.dto.response;

import com.dayo.careround.caretaskservice.data.models.enums.RefusalKind;
import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;

import java.time.Instant;
import java.util.UUID;

public record CareTaskResponse(
        UUID publicId,
        UUID patientId,
        String taskTypeName,
        int priority, // deprecated: use priorityLevel
        CareTaskOrigin origin,
        UUID carePlanId,
        UUID assignedNurseId,
        Instant windowStart,
        Instant deadline,
        CareTaskStatus status,
        UUID createdBy,
        Instant undoWindowExpiresAt,
        UUID carePlanPublicId,
        UUID wardId,
        Instant createdAt,
        Instant completedAt,
        boolean overdueDerived,
        UUID taskTypeId,
        PriorityLevel priorityLevel,
        Instant overdueAt, // when the overdue timer fired; null unless it has
        String cancellationReason, // PATIENT_DISCHARGED when the discharge cancelled it; null unless CANCELLED
        Instant startedAt, // also on an OVERDUE task that someone is doing
        UUID startedBy,
        OrderedMedicine medication, // null unless a doctor ordered a medicine
        RefusalKind refusalKind,
        String refusalReason,
        UUID refusedBy,
        Instant refusedAt,
        UUID cancelledBy,
        Instant cancelledAt,
        UUID previousNurseId, // who had it before a charge nurse moved it
        Instant previousStartedAt // that nurse had started it: ask, or check the chart, before giving anything
) {}