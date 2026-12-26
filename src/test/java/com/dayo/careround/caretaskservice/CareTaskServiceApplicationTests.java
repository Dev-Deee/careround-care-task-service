package com.dayo.careround.caretaskservice;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.*;
import com.dayo.careround.caretaskservice.data.repositories.*;
import com.dayo.careround.caretaskservice.dto.request.AttachMedicationDetailsRequest;
import com.dayo.careround.caretaskservice.dto.request.OrderMedicineRequest;
import com.dayo.careround.caretaskservice.exception.InvalidTaskStateException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.services.CareTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** The real database: what is stored of an order, and that one request is one order. */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "CI", matches = "true") // migrates and writes rows: only where the database is thrown away
class CareTaskServiceApplicationTests {

    @Autowired private CareTaskService service;
    @Autowired private CareTaskRepository tasks;
    @Autowired private MedicationDetailsRepository medicines;
    @Autowired private TaskTypeDefinitionRepository types;
    @Autowired private JdbcTemplate sql;
    @MockitoBean private PatientLookupClient patients;

    private final UUID ward = UUID.randomUUID(), doctor = UUID.randomUUID(), patient = UUID.randomUUID();
    private UUID type;

    @Test
    void contextLoads() {
    }

    @BeforeEach
    void setUp() {
        when(patients.wardOf(any())).thenReturn(ward);
        TaskTypeDefinition t = new TaskTypeDefinition();
        t.setName("Test medicine " + UUID.randomUUID());
        t.setDefaultPriority(3);
        t.setRequiresDoctorOrder(true);
        type = types.saveAndFlush(t).getId();
    }

    private OrderMedicineRequest order(UUID key, String amount, String frequency) {
        Instant from = Instant.parse("2030-01-01T09:00:00.123456789Z");
        return new OrderMedicineRequest(key, patient, type, null, null, from, from.plusSeconds(1800),
                new AttachMedicationDetailsRequest("Digoxin", new BigDecimal(amount), MedicationUnit.MILLIGRAM, MedicationRoute.ORAL, frequency, null));
    }

    @Test
    void aSmallDoseIsStoredExactlyAndItsRetryFindsIt() {
        UUID key = UUID.randomUUID();
        var first = service.orderMedicine(doctor, order(key, "0.125", "Once daily"));
        assertThat(first.created()).isTrue();
        CareTask stored = tasks.findByPublicId(first.order().publicId()).orElseThrow();
        assertThat(medicines.findByCareTaskId(stored.getId()).orElseThrow().getAmount()).isEqualByComparingTo("0.125");
        assertThat(service.holderOf(first.order().publicId())).isNull();

        var again = service.orderMedicine(doctor, order(key, "0.1250", "Once daily"));
        assertThat(again.created()).isFalse();
        assertThat(again.order().publicId()).isEqualTo(first.order().publicId());
        assertThat(again.order().medication().amount()).isEqualByComparingTo("0.125");
        assertThatThrownBy(() -> service.orderMedicine(doctor, order(key, "0.125", "Twice daily"))).isInstanceOf(InvalidTaskStateException.class);
        assertThat(count("care_tasks where patient_id = ?")).isEqualTo(1);
    }

    @Test
    void theSameRequestTwiceAtOnceIsOneOrder() throws Exception {
        UUID key = UUID.randomUUID();
        CyclicBarrier together = new CyclicBarrier(4);
        Callable<UUID> send = () -> {
            together.await(20, TimeUnit.SECONDS);
            return service.orderMedicine(doctor, order(key, "5", "Once daily")).order().publicId();
        };
        try (var pool = Executors.newFixedThreadPool(4)) {
            var answers = pool.invokeAll(List.of(send, send, send, send));
            UUID one = answers.getFirst().get();
            for (var a : answers) assertThat(a.get()).isEqualTo(one);
        }
        assertThat(count("care_tasks where patient_id = ?")).isEqualTo(1);
        assertThat(count("medication_details m join care_tasks t on t.id = m.care_task_id where t.patient_id = ?")).isEqualTo(1);
    }

    @Test
    void aMoveIsRecorded() {
        UUID from = UUID.randomUUID(), to = UUID.randomUUID(), charge = UUID.randomUUID();
        UUID task = service.orderMedicine(doctor, order(UUID.randomUUID(), "1", "Once")).order().publicId();
        service.claimOrStart(task, from);
        service.move(task, from, false, to, charge);
        assertThat(service.holderOf(task)).isEqualTo(to);
        assertThat(sql.queryForObject("select count(*) from care_task_moves where task_public_id = ? and from_nurse_id = ? and to_nurse_id = ? and moved_by = ? and was_started_at is not null",
                Integer.class, task, from, to, charge)).isEqualTo(1);
    }

    // The migration again, on a task from before it: every statement in it can be run twice.
    @Test
    void aTaskStartedBeforeTheMigrationKeepsWhoStartedIt() throws Exception {
        UUID nurse = UUID.randomUUID();
        UUID task = service.orderMedicine(doctor, order(UUID.randomUUID(), "1", "Once")).order().publicId();
        service.claimOrStart(task, nurse);
        sql.update("update care_tasks set started_at = null, started_by = null, status = 'OVERDUE' where public_id = ?", task);
        sql.update("update audit_log_entries set actor_id = ? where resource_id = ? and action = 'START'", nurse, task);
        sql.execute(Files.readString(Path.of("src/main/resources/db/migration/V3__task_safety.sql")));
        CareTask now = tasks.findByPublicId(task).orElseThrow();
        assertThat(now.getStartedBy()).isEqualTo(nurse);
        assertThat(now.getStartedAt()).isNotNull();
    }

    private int count(String what) {
        return sql.queryForObject("select count(*) from " + what, Integer.class, patient);
    }
}
