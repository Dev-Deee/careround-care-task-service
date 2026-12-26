package com.dayo.careround.caretaskservice.data.models;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Data;

import java.time.Instant;
import java.util.UUID;

/** Every time a charge nurse moved a task: who had it, and whether they had started it. Never changed afterwards. */
@Data
@Entity
@Table(name = "care_task_moves")
public class CareTaskMove {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;
    private UUID taskPublicId;
    private UUID fromNurseId; // null: it was in the ward pool
    private UUID toNurseId;
    private UUID movedBy;
    private Instant movedAt;
    private Instant wasStartedAt;
}
