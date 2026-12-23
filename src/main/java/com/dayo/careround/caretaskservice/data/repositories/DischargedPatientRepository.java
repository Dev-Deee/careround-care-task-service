package com.dayo.careround.caretaskservice.data.repositories;

import com.dayo.careround.caretaskservice.data.models.DischargedPatient;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface DischargedPatientRepository extends JpaRepository<DischargedPatient, UUID> {

    // One lock per patient, held until the transaction ends. Waits for whoever holds it.
    @Query(value = "select cast(pg_advisory_xact_lock(hashtextextended('patient:' || cast(:patientId as text), 0)) as text)",
            nativeQuery = true)
    String lockPatient(@Param("patientId") UUID patientId);

    // A query, never an entity lookup, so it always reads what is committed now.
    @Query("select count(d) from DischargedPatient d where d.patientId = :patientId")
    long countDischarged(@Param("patientId") UUID patientId);
}
