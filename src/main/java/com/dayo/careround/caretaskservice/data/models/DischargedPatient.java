package com.dayo.careround.caretaskservice.data.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.UUID;

// Patients whose discharge this service has handled. Written once per patient under the patient lock; readmission, if it
// is ever added, must delete the row.
@Data
@Entity
@NoArgsConstructor
@AllArgsConstructor
@Table(name = "discharged_patients")
public class DischargedPatient {

    @Id
    private UUID patientId;

    @Column(nullable = false)
    private Instant dischargedAt;
}
