package com.dayo.careround.caretaskservice.data.repositories;

import com.dayo.careround.caretaskservice.data.models.*;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;

import static org.assertj.core.api.Assertions.assertThatCode;

// Building the repositories validates every @Query and derived query against the entities. No database is contacted.
class RepositoryQueriesTest {

    @Test
    void careTaskQueriesAreValid() {
        Configuration cfg = new Configuration().addAnnotatedClass(CareTask.class).addAnnotatedClass(TaskTypeDefinition.class)
                .addAnnotatedClass(CarePlan.class).addAnnotatedClass(CareProtocol.class).addAnnotatedClass(MedicationDetails.class)
                .addAnnotatedClass(OutboxEvent.class).addAnnotatedClass(DischargedPatient.class)
                .setProperty("hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect")
                .setProperty("hibernate.boot.allow_jdbc_metadata_access", "false");
        try (SessionFactory sf = cfg.buildSessionFactory(); var em = sf.createEntityManager()) {
            JpaRepositoryFactory factory = new JpaRepositoryFactory(em);
            for (Class<?> repo : new Class<?>[]{CareTaskRepository.class, CarePlanRepository.class, CareProtocolRepository.class,
                    MedicationDetailsRepository.class, OutboxEventRepository.class, TaskTypeDefinitionRepository.class,
                    DischargedPatientRepository.class}) {
                assertThatCode(() -> factory.getRepository(repo)).as(repo.getSimpleName()).doesNotThrowAnyException();
            }
        }
    }
}
