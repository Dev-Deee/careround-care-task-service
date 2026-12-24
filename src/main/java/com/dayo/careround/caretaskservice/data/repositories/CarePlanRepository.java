package com.dayo.careround.caretaskservice.data.repositories;

import jakarta.persistence.LockModeType;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CarePlanRepository extends JpaRepository<CarePlan, UUID> {
    Optional<CarePlan> findByPublicId(UUID publicId);

    // Ids only: the timed job loads each plan under its lock, in its own transaction.
    @Query("select p.id from CarePlan p where p.active = true order by p.id")
    List<UUID> findActiveIds();

    @Query("select p.patientId from CarePlan p where p.id = :id")
    Optional<UUID> findPatientIdById(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CarePlan p where p.id = :id")
    Optional<CarePlan> findForUpdateById(@Param("id") UUID id);

    // The patient's active plans, locked in id order (discharge).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from CarePlan p where p.patientId = :patientId and p.active = true order by p.id")
    List<CarePlan> lockActiveByPatientId(@Param("patientId") UUID patientId);

    @Query("select p.patientId from CarePlan p where p.publicId = :publicId")
    Optional<UUID> findPatientIdByPublicId(@Param("publicId") UUID publicId);
}
