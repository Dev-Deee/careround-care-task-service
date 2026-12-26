package com.dayo.careround.caretaskservice.data.repositories;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CareTaskRepository extends JpaRepository<CareTask, UUID>, JpaSpecificationExecutor<CareTask> {
    Optional<CareTask> findByPublicId(UUID publicId);

    // Row lock for the overdue timer: concurrent firings of the same task serialise and the second sees OVERDUE.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from CareTask t where t.publicId = :publicId")
    Optional<CareTask> findForUpdateByPublicId(@Param("publicId") UUID publicId);

    List<CareTask> findByStatusIn(Collection<CareTaskStatus> statuses);

    // The patient's tasks in the given states, row-locked in id order (discharge cancellation).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from CareTask t where t.patientId = :patientId and t.status in :statuses order by t.id")
    List<CareTask> lockByPatientIdAndStatusIn(@Param("patientId") UUID patientId,
                                             @Param("statuses") Collection<CareTaskStatus> statuses);
    List<CareTask> findByPatientId(UUID patientId);
    List<CareTask> findByAssignedNurseIdAndStatus(UUID assignedNurseId, CareTaskStatus status);
    List<CareTask> findByPatientIdAndStatusIn(UUID patientId, List<CareTaskStatus> statuses);
    List<CareTask> findByStatusAndDeadlineBefore(CareTaskStatus status, Instant now);
    // When the plan's latest task is due; empty when it has none yet.
    @Query("select max(t.deadline) from CareTask t where t.carePlanId = :carePlanId")
    Optional<Instant> findLatestDeadline(@Param("carePlanId") UUID carePlanId);

    @Query("select t.status, count(t) from CareTask t where t.wardId = :wardId and t.deadline >= :from"
            + " and t.deadline < :to and t.status <> com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus.RETRACTED"
            + " group by t.status")
    List<Object[]> countByStatus(@Param("wardId") UUID wardId, @Param("from") Instant from, @Param("to") Instant to);

    @Query("select t.priority, count(t) from CareTask t where t.wardId = :wardId and t.deadline >= :from"
            + " and t.deadline < :to and t.status <> com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus.RETRACTED"
            + " group by t.priority")
    List<Object[]> countByPriority(@Param("wardId") UUID wardId, @Param("from") Instant from, @Param("to") Instant to);

    long countByWardIdAndStatusInAndDeadlineBefore(UUID wardId, Collection<CareTaskStatus> statuses, Instant now);

    Optional<CareTask> findFirstByWardIdAndStatusInAndDeadlineBeforeOrderByDeadlineAsc(
            UUID wardId, Collection<CareTaskStatus> statuses, Instant now);

    // Medication orders (tasks with medication details) a prescriber created for a patient.
    @Query(value = "select t from CareTask t where t.patientId = :patientId and t.createdBy = :createdBy"
            + " and exists (select 1 from MedicationDetails m where m.careTaskId = t.id)",
            countQuery = "select count(t) from CareTask t where t.patientId = :patientId and t.createdBy = :createdBy"
            + " and exists (select 1 from MedicationDetails m where m.careTaskId = t.id)")
    Page<CareTask> findMedicationOrders(@Param("patientId") UUID patientId, @Param("createdBy") UUID createdBy,
                                        Pageable pageable);

    Optional<CareTask> findByCreatedByAndOrderKey(UUID createdBy, UUID orderKey);

    // One row: { assigned nurse }, which may be null.
    @Query("select t.assignedNurseId from CareTask t where t.publicId = :publicId")
    List<UUID> findAssignedNurseId(@Param("publicId") UUID publicId);

    // The id only, so that the entity is not loaded before its row is locked.
    @Query("select t.patientId from CareTask t where t.publicId = :publicId")
    Optional<UUID> findPatientIdByPublicId(@Param("publicId") UUID publicId);
}
