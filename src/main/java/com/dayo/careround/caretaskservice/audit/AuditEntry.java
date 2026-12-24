package com.dayo.careround.caretaskservice.audit;

import jakarta.persistence.*;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/** One link of this service's audit chain. Ids only: no names, note text, phone numbers or codes. Rows are only ever added, by AuditLog. */
@Data
@Entity
@Table(name = "audit_log_entries", indexes = {
        @Index(name = "idx_audit_patient", columnList = "patientId, seq"),
        @Index(name = "idx_audit_actor", columnList = "actorId, seq")})
public class AuditEntry {

    @Id
    private Long seq; // 1, 2, 3 ... without gaps

    @Column(nullable = false)
    private Instant timestamp;

    @Column
    private UUID actorId; // null for SYSTEM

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
    private UUID wardContext; // the patient's ward

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private WardCheck wardCheck;

    @Column
    private Instant occurredAt; // only for an entry added late: when it really happened. timestamp is when it was added

    @Column(length = 500)
    private String reason;

    @Column(length = 64)
    private String previousHash; // null for the first entry

    @Column(nullable = false, unique = true, length = 64)
    private String entryHash;
}
