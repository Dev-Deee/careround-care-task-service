package com.dayo.careround.caretaskservice.audit;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/** An entry of an emergency, or of work of the system, that could not be written to the chain at the time. It stays here after it was added late. Ids only. */
@Data
@Entity
@Table(name = "audit_missed_entries")
public class AuditMissedEntry {

    @Id
    private UUID id;

    @Column(nullable = false)
    private Instant occurredAt;

    @Column
    private UUID actorId;

    @Column(nullable = false)
    private String actorRole;

    @Column(nullable = false)
    private String action;

    @Column(nullable = false)
    private String resourceType;

    @Column
    private UUID resourceId;

    @Column
    private UUID patientId;

    @Column
    private UUID wardContext;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private WardCheck wardCheck;

    @Column(length = 500)
    private String reason;

    @Column(nullable = false)
    private String cause;

    @Column
    private Integer position; // the order within one change

    @Column
    private Instant addedAt; // null while it waits

    @Column
    private Long addedSeq; // the entry in the chain
}
