package com.dayo.careround.caretaskservice.data.models;

import com.dayo.careround.caretaskservice.data.models.enums.RefusalKind;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

@Data
@Entity
@Table(name = "care_tasks")
public class CareTask {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, unique = true, updatable = false)
    private UUID publicId = UUID.randomUUID();

    @Column(nullable = false)
    private UUID patientId;

    // The patient's ward (publicId) at creation, from patient-service. Null for older rows (see README backfill).
    @Column
    private UUID wardId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "task_type_id", nullable = false)
    private TaskTypeDefinition type;

    @Column(nullable = false)
    private int priority;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private CareTaskOrigin origin;

    @Column
    private UUID carePlanId; // deprecated: plan internal id (scheduler) or whatever a client sent; use carePlanPublicId

    // The plan's publicId (client-facing id). Null for tasks created before it existed (see README backfill SQL).
    @Column
    private UUID carePlanPublicId;

    @Column
    private UUID assignedNurseId;

    @Column(nullable = false)
    private Instant windowStart;

    @Column(nullable = false)
    private Instant deadline;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private CareTaskStatus status = CareTaskStatus.PENDING;

    @Column(nullable = false)
    private UUID createdBy;

    @Column(nullable = false)
    private Instant undoWindowExpiresAt;

    // Null for rows created before these columns existed.
    @Column(updatable = false)
    private Instant createdAt = Instant.now();

    // When the task reached COMPLETED (the administered time for medication tasks).
    @Column
    private Instant completedAt;

    // When the overdue timer fired (status became OVERDUE). Null otherwise.
    @Column
    private Instant overdueAt;

    @Column
    private UUID cancelledBy;

    @Column
    private String cancellationReason;

    @Column
    private UUID refusedBy;

    @Column
    private String refusalReason;

    @Column
    private Instant refusedAt;

    @Enumerated(EnumType.STRING)
    @Column
    private RefusalKind refusalKind;

    @Column
    private Instant cancelledAt;

    // Set on start, also when the task is OVERDUE and stays so: someone is giving this dose already.
    @Column
    private Instant startedAt;

    @Column
    private UUID startedBy;

    // The key of the request that ordered it: a repeated request finds this order instead of making a second one.
    @Column(updatable = false)
    private UUID orderKey;

    // What that request asked for, so that the same key with another dose, time or nurse is refused.
    @Column(updatable = false, length = 64)
    private String orderHash;

    // The last nurse a charge nurse took it from, and when that nurse had started it. All moves: care_task_moves.
    @Column
    private UUID previousNurseId;

    @Column
    private Instant previousStartedAt;
}
