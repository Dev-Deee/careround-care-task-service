package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.audit.PatientAccess;
import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.CareTaskMove;
import com.dayo.careround.caretaskservice.data.models.MedicationDetails;
import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.*;
import com.dayo.careround.caretaskservice.data.repositories.*;
import com.dayo.careround.caretaskservice.dto.request.AttachMedicationDetailsRequest;
import com.dayo.careround.caretaskservice.dto.request.CancelCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.OrderMedicineRequest;
import com.dayo.careround.caretaskservice.dto.request.RefuseCareTaskRequest;
import com.dayo.careround.caretaskservice.exception.*;
import com.dayo.careround.caretaskservice.grpc.ChargeVerificationClient;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.grpc.StaffDutyClient;
import com.dayo.careround.caretaskservice.grpc.StaffDutyClient.OnDuty;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.*;

/** A dose is never given twice or lost in silence: starting, refusing, stopping, moving and ordering. */
class TaskSafetyTest {

    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    private final TaskTypeDefinitionRepository types = mock(TaskTypeDefinitionRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final MedicationDetailsRepository details = mock(MedicationDetailsRepository.class);
    private final CareTaskMoveRepository moves = mock(CareTaskMoveRepository.class);
    private final PatientGate gate = mock(PatientGate.class);
    private final PatientLookupClient patients = mock(PatientLookupClient.class);
    private final CareTaskService service = new CareTaskService(tasks, types, outbox, mock(CarePlanRepository.class), patients,
            new ObjectMapper(), new MedicationRule(details), mock(OverdueScheduler.class), gate, mock(PatientAccess.class), details, moves);
    private final ChargeVerificationClient charge = mock(ChargeVerificationClient.class);
    private final StaffDutyClient duty = mock(StaffDutyClient.class);
    private final TaskMoveService mover = new TaskMoveService(service, charge, duty);

    private final UUID doctor = UUID.randomUUID(), nurse = UUID.randomUUID(), other = UUID.randomUUID(), inCharge = UUID.randomUUID(), ward = UUID.randomUUID();
    private final CareTask task = new CareTask();
    private final MedicationDetails medicine = new MedicationDetails();

    @BeforeEach
    void aMedicineInTheNursesHands() {
        task.setId(UUID.randomUUID());
        task.setPatientId(UUID.randomUUID());
        task.setWardId(ward);
        task.setType(new TaskTypeDefinition());
        task.setOrigin(CareTaskOrigin.DOCTOR_ORDER);
        task.setCreatedBy(doctor);
        task.setAssignedNurseId(nurse);
        task.setDeadline(Instant.now().plusSeconds(600));
        task.setUndoWindowExpiresAt(Instant.now().plusSeconds(10));
        medicine.setDrugName("Drug");
        medicine.setAmount(BigDecimal.ONE);
        medicine.setUnit(MedicationUnit.TABLET);
        medicine.setRoute(MedicationRoute.ORAL);
        when(details.findByCareTaskId(task.getId())).thenReturn(Optional.of(medicine));
        when(tasks.findForUpdateByPublicId(task.getPublicId())).thenReturn(Optional.of(task));
        when(tasks.findAssignedNurseId(task.getPublicId())).thenAnswer(i -> Collections.singletonList(task.getAssignedNurseId()));
        when(charge.isActiveChargeNurse(ward, inCharge)).thenReturn(true);
        onDuty(nurse, other);
    }

    private void onDuty(UUID... nurses) {
        Map<UUID, OnDuty> map = new HashMap<>();
        for (UUID n : nurses) map.put(n, new OnDuty(ward, true));
        when(duty.onDuty(anyCollection())).thenReturn(map);
    }

    private List<OutboxEvent> events(String type) {
        ArgumentCaptor<OutboxEvent> saved = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox, atLeast(0)).save(saved.capture());
        return saved.getAllValues().stream().filter(e -> e.getEventType().equals(type)).toList();
    }

    @Test
    void aLateDoseShowsWhoIsGivingItAndSince() {
        task.setStatus(CareTaskStatus.OVERDUE);
        var first = service.claimOrStart(task.getPublicId(), nurse);
        assertThat(first.status()).isEqualTo(CareTaskStatus.OVERDUE);
        assertThat(first.startedBy()).isEqualTo(nurse);
        assertThat(first.startedAt()).isNotNull();
        assertThat(service.claimOrStart(task.getPublicId(), nurse).startedAt()).isEqualTo(first.startedAt());
    }

    @Test
    void refusingALateMedicineClosesItsAlertAndTellsTheDoctorWithoutTheReason() throws Exception {
        task.setStatus(CareTaskStatus.OVERDUE);
        var refused = service.refuse(task.getPublicId(), nurse, new RefuseCareTaskRequest("said no, secret words", RefusalKind.PATIENT_REFUSED));
        assertThat(refused.status()).isEqualTo(CareTaskStatus.REFUSED);
        assertThat(refused.refusalKind()).isEqualTo(RefusalKind.PATIENT_REFUSED);
        assertThat(events("TASK_CANCELLED")).hasSize(1);
        assertThat(events("MEDICATION_NOT_GIVEN")).singleElement().satisfies(e -> {
            var p = new ObjectMapper().readTree(e.getPayload());
            assertThat(p.get("prescribedBy").asText()).isEqualTo(doctor.toString());
            assertThat(p.get("outcome").asText()).isEqualTo("REFUSED");
            assertThat(p.get("refusalKind").asText()).isEqualTo("PATIENT_REFUSED");
            assertThat(e.getPayload()).doesNotContain("secret").doesNotContain("Drug");
        });
    }

    @Test
    void aRefusalWithoutAKindMeansUnsafeAsBefore() {
        assertThat(service.refuse(task.getPublicId(), nurse, new RefuseCareTaskRequest("reason", null)).refusalKind()).isEqualTo(RefusalKind.UNSAFE);
        assertThat(events("TASK_CANCELLED")).isEmpty();
    }

    @Test
    void theDoctorIsToldAboutSomebodyElsesCancellationOfAMedicineOnly() {
        service.cancel(task.getPublicId(), doctor, new CancelCareTaskRequest("mine"));
        assertThat(events("MEDICATION_NOT_GIVEN")).isEmpty();
        task.setStatus(CareTaskStatus.PENDING);
        when(details.findByCareTaskId(task.getId())).thenReturn(Optional.empty());
        service.cancel(task.getPublicId(), nurse, new CancelCareTaskRequest("no medicine"));
        assertThat(events("MEDICATION_NOT_GIVEN")).isEmpty();
        task.setStatus(CareTaskStatus.PENDING);
        when(details.findByCareTaskId(task.getId())).thenReturn(Optional.of(medicine));
        service.cancel(task.getPublicId(), nurse, new CancelCareTaskRequest("medicine"));
        assertThat(events("MEDICATION_NOT_GIVEN")).hasSize(1);
    }

    @Test
    void aDoctorOfTheWardStopsAnyOpenOrderButNoNursingTask() {
        var stop = new CancelCareTaskRequest("wrong drug");
        assertThatThrownBy(() -> service.cancel(task.getPublicId(), other, false, stop)).isInstanceOf(InvalidTaskStateException.class);
        task.setOrigin(CareTaskOrigin.NURSING_CARE_PLAN);
        assertThatThrownBy(() -> service.cancel(task.getPublicId(), other, true, stop)).isInstanceOf(InvalidTaskStateException.class);
        task.setOrigin(CareTaskOrigin.DOCTOR_ORDER);
        task.setStatus(CareTaskStatus.OVERDUE);
        assertThat(service.cancel(task.getPublicId(), other, true, stop).status()).isEqualTo(CareTaskStatus.CANCELLED);
        assertThat(events("MEDICATION_NOT_GIVEN")).hasSize(1);
    }

    @Test
    void aFinishedTaskIsNeitherCancelledRefusedNorUndone() {
        for (CareTaskStatus done : List.of(CareTaskStatus.COMPLETED, CareTaskStatus.REFUSED, CareTaskStatus.CANCELLED, CareTaskStatus.RETRACTED)) {
            task.setStatus(done);
            assertThatThrownBy(() -> service.cancel(task.getPublicId(), doctor, new CancelCareTaskRequest("x"))).isInstanceOf(InvalidTaskStateException.class);
            assertThatThrownBy(() -> service.refuse(task.getPublicId(), nurse, new RefuseCareTaskRequest("x", null))).isInstanceOf(InvalidTaskStateException.class);
            assertThatThrownBy(() -> service.retract(task.getPublicId(), doctor)).isInstanceOf(InvalidTaskStateException.class);
            assertThat(task.getStatus()).isEqualTo(done);
        }
    }

    @Test
    void aTaskNobodyStartedMovesAndTheRecordKeepsWhoHadIt() {
        task.setStatus(CareTaskStatus.OVERDUE);
        var moved = mover.move(task.getPublicId(), ward, other, inCharge);
        assertThat(moved.assignedNurseId()).isEqualTo(other);
        assertThat(moved.previousNurseId()).isEqualTo(nurse);
        assertThat(moved.status()).isEqualTo(CareTaskStatus.OVERDUE);
        ArgumentCaptor<CareTaskMove> kept = ArgumentCaptor.forClass(CareTaskMove.class);
        verify(moves).save(kept.capture());
        assertThat(kept.getValue().getFromNurseId()).isEqualTo(nurse);
        assertThat(kept.getValue().getMovedBy()).isEqualTo(inCharge);
    }

    @Test
    void aStartedTaskStaysUntilItsNurseHasGoneHome() {
        for (CareTaskStatus status : List.of(CareTaskStatus.PENDING, CareTaskStatus.OVERDUE)) {
            task.setStatus(status);
            task.setAssignedNurseId(nurse);
            task.setStartedAt(null);
            service.claimOrStart(task.getPublicId(), nurse);
            Instant started = task.getStartedAt();
            onDuty(nurse, other);
            assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, inCharge)).isInstanceOf(InvalidTaskStateException.class);
            assertThat(task.getAssignedNurseId()).isEqualTo(nurse);
            onDuty(other);
            var moved = mover.move(task.getPublicId(), ward, other, inCharge);
            assertThat(moved.status()).isEqualTo(status);
            assertThat(moved.startedAt()).isNull();
            assertThat(moved.previousStartedAt()).isEqualTo(started); // the next nurse must know that it may have been given
        }
    }

    @Test
    void onlyTheChargeNurseMovesAndOnlyToANurseClockedInOnTheWard() {
        assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, nurse)).isInstanceOf(AccessDeniedException.class);
        onDuty(nurse);
        assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, inCharge)).isInstanceOf(InvalidTaskStateException.class);
        when(duty.onDuty(anyCollection())).thenReturn(Map.of(other, new OnDuty(UUID.randomUUID(), true)));
        assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, inCharge)).isInstanceOf(InvalidTaskStateException.class);
        when(duty.onDuty(anyCollection())).thenReturn(Map.of(other, new OnDuty(ward, false)));
        assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, inCharge)).isInstanceOf(InvalidTaskStateException.class);
        assertThat(task.getAssignedNurseId()).isEqualTo(nurse);
    }

    @Test
    void aTaskClaimedWhileWardServiceAnsweredDoesNotMove() {
        when(tasks.findAssignedNurseId(task.getPublicId())).thenReturn(Collections.singletonList(null)); // read from the pool, then claimed
        assertThatThrownBy(() -> mover.move(task.getPublicId(), ward, other, inCharge)).isInstanceOf(TaskAlreadyClaimedException.class);
    }

    private OrderMedicineRequest order(UUID key, String drug) {
        return new OrderMedicineRequest(key, task.getPatientId(), UUID.randomUUID(), null, null, Instant.now(), Instant.now().plusSeconds(60),
                new AttachMedicationDetailsRequest(drug, BigDecimal.ONE, MedicationUnit.TABLET, MedicationRoute.ORAL, "Once", null));
    }

    @Test
    void anOrderIsSavedWithItsMedicine() {
        when(types.findById(any())).thenReturn(Optional.of(new TaskTypeDefinition()));
        when(patients.wardOf(any())).thenReturn(ward);
        var ordered = service.orderMedicine(doctor, order(UUID.randomUUID(), "Drug"));
        assertThat(ordered.created()).isTrue();
        assertThat(ordered.order().origin()).isEqualTo(CareTaskOrigin.DOCTOR_ORDER);
        assertThat(ordered.order().medication().drugName()).isEqualTo("Drug");
        verify(tasks).save(any());
        verify(details).save(any());
    }

    @Test
    void theSameKeyNeverMakesASecondDose() {
        UUID key = UUID.randomUUID();
        when(types.findById(any())).thenReturn(Optional.of(new TaskTypeDefinition()));
        OrderMedicineRequest request = order(key, "Drug");
        task.setOrderHash(request.fingerprint());
        // Not there at first, there once the patient's lock is held: two equal requests at the same time.
        when(tasks.findByCreatedByAndOrderKey(doctor, key)).thenReturn(Optional.empty(), Optional.of(task));
        when(gate.lockAndCheckDischarged(any())).thenReturn(true); // even if the patient went home in between
        assertThat(service.orderMedicine(doctor, request).created()).isFalse();
        assertThat(service.orderMedicine(doctor, request).order().publicId()).isEqualTo(task.getPublicId());
        assertThatThrownBy(() -> service.orderMedicine(doctor, order(key, "Another"))).isInstanceOf(InvalidTaskStateException.class);
        verify(tasks, never()).save(any());
        verify(details, never()).save(any());
    }

    @Test
    void aStartedTaskCannotBeUndone() {
        service.claimOrStart(task.getPublicId(), nurse);
        assertThatThrownBy(() -> service.retract(task.getPublicId(), doctor)).isInstanceOf(InvalidTaskStateException.class);
        assertThat(task.getStatus()).isEqualTo(CareTaskStatus.IN_PROGRESS);
    }

    @Test
    void nothingIsOrderedForADischargedPatient() {
        when(types.findById(any())).thenReturn(Optional.of(new TaskTypeDefinition()));
        when(gate.lockAndCheckDischarged(any())).thenReturn(true);
        assertThatThrownBy(() -> service.orderMedicine(doctor, order(UUID.randomUUID(), "Drug"))).isInstanceOf(PatientDischargedException.class);
        verify(tasks, never()).save(any());
    }
}
