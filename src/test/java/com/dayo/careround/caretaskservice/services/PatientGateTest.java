package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.models.CareProtocol;
import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.repositories.*;
import com.dayo.careround.caretaskservice.dto.request.CancelCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.CreateCarePlanRequest;
import com.dayo.careround.caretaskservice.dto.request.CreateCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.RefuseCareTaskRequest;
import com.dayo.careround.caretaskservice.exception.DownstreamServiceUnavailableException;
import com.dayo.careround.caretaskservice.exception.InvalidTaskStateException;
import com.dayo.careround.caretaskservice.exception.PatientDischargedException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** No task or care plan is created for a discharged patient, in all three places that create one. */
class PatientGateTest {

    private final DischargedPatientRepository discharged = mock(DischargedPatientRepository.class);
    private final PatientGate gate = new PatientGate(discharged);
    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    private final CarePlanRepository plans = mock(CarePlanRepository.class);
    private final CareProtocolRepository protocols = mock(CareProtocolRepository.class);
    private final TaskTypeDefinitionRepository types = mock(TaskTypeDefinitionRepository.class);
    private final PatientLookupClient patients = mock(PatientLookupClient.class);
    private final OverdueScheduler scheduler = mock(OverdueScheduler.class);
    private final CarePlanTaskGenerator generator = new CarePlanTaskGenerator(plans, tasks, patients, gate, scheduler, mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class));
    private final CarePlanService planService = new CarePlanService(generator, gate, plans, protocols, patients, mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class));
    private final CareTaskService taskService = new CareTaskService(tasks, types, mock(OutboxEventRepository.class), plans, patients,
            new ObjectMapper(), new MedicationRule(mock(MedicationDetailsRepository.class)), scheduler, gate, mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class), mock(MedicationDetailsRepository.class), mock(com.dayo.careround.caretaskservice.data.repositories.CareTaskMoveRepository.class));
    private final UUID patient = UUID.randomUUID(), nurse = UUID.randomUUID(), ward = UUID.randomUUID();
    private final TaskTypeDefinition type = new TaskTypeDefinition();
    private final CareProtocol protocol = new CareProtocol();

    @BeforeEach
    void setUp() {
        type.setId(UUID.randomUUID());
        type.setDefaultPriority(2);
        protocol.setId(UUID.randomUUID());
        protocol.setTaskType(type);
        protocol.setIntervalHours(4);
        when(types.findById(type.getId())).thenReturn(Optional.of(type));
        when(protocols.findById(protocol.getId())).thenReturn(Optional.of(protocol));
        when(patients.wardOf(patient)).thenReturn(ward);
    }

    private void isDischarged() {
        when(discharged.countDischarged(patient)).thenReturn(1L);
    }

    private CreateCareTaskRequest taskRequest() {
        Instant now = Instant.now();
        return new CreateCareTaskRequest(patient, type.getId(), null, CareTaskOrigin.NURSING_CARE_PLAN, null, null, now, now.plusSeconds(60), null);
    }

    private CarePlan plan(boolean active) {
        CarePlan p = new CarePlan();
        p.setId(UUID.randomUUID());
        p.setPatientId(patient);
        p.setProtocol(protocol);
        p.setIntervalHours(4);
        p.setActive(active);
        p.setCreatedBy(nurse);
        when(plans.findPatientIdById(p.getId())).thenReturn(Optional.of(patient));
        when(plans.findForUpdateById(p.getId())).thenReturn(Optional.of(p));
        return p;
    }

    @Test
    void aTaskIsRefusedWhenTheDischargeGotTheLockFirst() {
        isDischarged();

        assertThatThrownBy(() -> taskService.create(nurse, "NURSE", taskRequest())).isInstanceOf(PatientDischargedException.class);

        verify(tasks, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @Test
    void aTaskIsSavedOnlyAfterPatientServiceThenTheLockThenTheFreshCheck() {
        taskService.create(nurse, "NURSE", taskRequest());

        var order = inOrder(patients, discharged, tasks);
        order.verify(patients).wardOf(patient);
        order.verify(discharged).lockPatient(patient);
        order.verify(discharged).countDischarged(patient);
        order.verify(tasks).save(any());
    }

    @Test
    void aCarePlanIsRefusedAndItsFirstTaskWithIt() {
        isDischarged();

        assertThatThrownBy(() -> planService.create(nurse, "NURSE", new CreateCarePlanRequest(patient, protocol.getId())))
                .isInstanceOf(PatientDischargedException.class);

        verify(plans, never()).save(any());
        verify(tasks, never()).save(any());
    }

    @Test
    void aCarePlanLocksThePatientBeforeItsPlanAndTask() {
        planService.create(nurse, "NURSE", new CreateCarePlanRequest(patient, protocol.getId()));

        var order = inOrder(patients, discharged, plans, tasks);
        order.verify(patients).wardOf(patient);
        order.verify(discharged).lockPatient(patient);
        order.verify(plans).save(any());
        order.verify(tasks).save(any());
    }

    @Test
    void theTimedJobTakesPatientThenPlanAndSavesOneTask() {
        CarePlan p = plan(true);

        assertThat(generator.generateIfDue(p.getId())).isTrue();

        var order = inOrder(patients, discharged, plans, tasks);
        order.verify(patients).wardOf(patient);
        order.verify(discharged).lockPatient(patient);
        order.verify(plans).findForUpdateById(p.getId());
        order.verify(tasks).save(any());
    }

    @Test
    void theTimedJobCreatesNothingForADischargedPatientOrAStoppedOrUnduePlan() {
        CarePlan stopped = plan(false);
        assertThat(generator.generateIfDue(stopped.getId())).isFalse();

        CarePlan undue = plan(true);
        when(tasks.findLatestDeadline(undue.getId())).thenReturn(Optional.of(Instant.now().plusSeconds(60)));
        assertThat(generator.generateIfDue(undue.getId())).isFalse();

        CarePlan meanwhile = plan(true); // another instance created the task while this one waited for the lock
        when(tasks.findLatestDeadline(meanwhile.getId())).thenReturn(Optional.empty(), Optional.of(Instant.now().plusSeconds(60)));
        assertThat(generator.generateIfDue(meanwhile.getId())).isFalse();

        isDischarged();
        CarePlan ofDischarged = plan(true);
        assertThat(generator.generateIfDue(ofDischarged.getId())).isFalse();
        verify(plans, never()).findForUpdateById(ofDischarged.getId());

        verify(tasks, never()).save(any());
    }

    @Test
    void theTimedJobSkipsAPatientThatPatientServiceSaysIsDischargedButRunsWithoutAWardWhenItIsDown() {
        CarePlan p = plan(true);
        when(patients.wardOf(patient)).thenThrow(new PatientDischargedException("x"));
        assertThat(generator.generateIfDue(p.getId())).isFalse();

        doThrow(new DownstreamServiceUnavailableException("down", null)).when(patients).wardOf(patient);
        assertThat(generator.generateIfDue(p.getId())).isTrue();
    }

    @Test
    void onePlanThatFailsDoesNotStopTheOthers() {
        CarePlan first = plan(true), broken = plan(true), last = plan(true);
        when(plans.findActiveIds()).thenReturn(List.of(first.getId(), broken.getId(), last.getId()));
        when(plans.findForUpdateById(broken.getId())).thenThrow(new IllegalStateException("bad row"));

        planService.generateDueTasks();

        verify(tasks, times(2)).save(any());
    }

    @Test
    void theDischargeIsRecordedOnce() {
        Instant at = Instant.now();
        gate.lockAndRecordDischarge(patient, at);
        isDischarged();
        gate.lockAndRecordDischarge(patient, at);

        verify(discharged, times(1)).saveAndFlush(any());
        verify(discharged, times(2)).lockPatient(patient);
    }

    @Test
    void aTaskCancelledByTheDischargeCannotBeClaimed() {
        CareTask cancelled = new CareTask();
        cancelled.setStatus(CareTaskStatus.CANCELLED);
        when(tasks.findForUpdateByPublicId(cancelled.getPublicId())).thenReturn(Optional.of(cancelled));

        assertThatThrownBy(() -> taskService.claimOrStart(cancelled.getPublicId(), nurse)).isInstanceOf(InvalidTaskStateException.class);

        verify(tasks, never()).findByPublicId(any());
        verify(tasks, never()).save(any());
    }

    @Test
    void refuseCancelAndRetractReadTheTaskOnlyUnderItsLock() {
        CareTask t = new CareTask();
        t.setOrigin(CareTaskOrigin.DOCTOR_ORDER);
        t.setStatus(CareTaskStatus.CANCELLED);
        t.setCreatedBy(nurse);
        t.setAssignedNurseId(nurse);
        t.setUndoWindowExpiresAt(Instant.now().plusSeconds(10));
        when(tasks.findForUpdateByPublicId(t.getPublicId())).thenReturn(Optional.of(t));

        assertThatThrownBy(() -> taskService.refuse(t.getPublicId(), nurse, new RefuseCareTaskRequest("unsafe", null))).isInstanceOf(InvalidTaskStateException.class);
        assertThatThrownBy(() -> taskService.cancel(t.getPublicId(), nurse, new CancelCareTaskRequest("no longer needed"))).isInstanceOf(InvalidTaskStateException.class);
        assertThatThrownBy(() -> taskService.retract(t.getPublicId(), nurse)).isInstanceOf(InvalidTaskStateException.class);

        verify(tasks, times(3)).findForUpdateByPublicId(t.getPublicId());
        verify(tasks, never()).findByPublicId(any());
    }
}
