package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.models.CarePlan;
import com.dayo.careround.caretaskservice.data.repositories.CarePlanRepository;
import com.dayo.careround.caretaskservice.data.repositories.CareTaskRepository;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DischargeTaskCancellerTest {

    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    private final OverdueScheduler scheduler = mock(OverdueScheduler.class);
    private final CarePlanRepository plans = mock(CarePlanRepository.class);
    private final PatientGate gate = mock(PatientGate.class);
    private final DischargeTaskCanceller canceller = new DischargeTaskCanceller(tasks, plans, scheduler, gate, mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class));
    private final UUID patient = UUID.randomUUID();

    private CareTask task(CareTaskStatus status) {
        CareTask t = new CareTask();
        t.setPatientId(patient);
        t.setStatus(status);
        return t;
    }

    @Test
    void everyOwedTaskIsCancelledBySystemWithTheReasonAndItsTimerDropped() {
        List<CareTask> open = List.of(task(CareTaskStatus.PENDING), task(CareTaskStatus.IN_PROGRESS), task(CareTaskStatus.OVERDUE));
        when(tasks.lockByPatientIdAndStatusIn(eq(patient), any())).thenReturn(open);

        assertThat(canceller.cancelForDischarge(patient)).isEqualTo(3);

        for (CareTask t : open) {
            assertThat(t.getStatus()).isEqualTo(CareTaskStatus.CANCELLED);
            assertThat(t.getCancelledBy()).isEqualTo(new UUID(0L, 0L));
            assertThat(t.getCancellationReason()).isEqualTo("PATIENT_DISCHARGED");
            assertThat(t.getCompletedAt()).isNull();
            verify(tasks).save(t);
            verify(scheduler).removeAfterCommit(t.getPublicId());
        }
    }

    @Test
    void onlyPendingInProgressAndOverdueAreAskedFor() {
        when(tasks.lockByPatientIdAndStatusIn(eq(patient), any())).thenReturn(List.of());
        canceller.cancelForDischarge(patient);
        verify(tasks).lockByPatientIdAndStatusIn(patient,
                List.of(CareTaskStatus.PENDING, CareTaskStatus.IN_PROGRESS, CareTaskStatus.OVERDUE));
    }

    @Test
    void theActiveCarePlansAreDeactivatedSoNoTaskIsGeneratedAfterDischarge() {
        CarePlan a = new CarePlan(), b = new CarePlan();
        a.setPatientId(patient); b.setPatientId(patient);
        when(plans.lockActiveByPatientId(patient)).thenReturn(List.of(a, b));

        assertThat(canceller.deactivatePlansForDischarge(patient)).isEqualTo(2);

        assertThat(a.isActive()).isFalse();
        assertThat(b.isActive()).isFalse();
        verify(plans).save(a);
        verify(plans).save(b);
    }

    @Test
    void aRedeliveryDeactivatesNoPlan() {
        when(plans.lockActiveByPatientId(patient)).thenReturn(List.of());
        assertThat(canceller.deactivatePlansForDischarge(patient)).isZero();
        verify(plans, never()).save(any());
    }

    @Test
    void aRedeliveryFindsNothingAndChangesNothing() {
        when(tasks.lockByPatientIdAndStatusIn(eq(patient), any())).thenReturn(List.of());
        assertThat(canceller.cancelForDischarge(patient)).isZero();
        verify(tasks, never()).save(any());
        verifyNoInteractions(scheduler);
    }

    @Test
    void theDischargeIsRecordedUnderThePatientLockBeforeAnyPlanOrTaskIsTouched() {
        java.time.Instant at = java.time.Instant.parse("2026-12-23T09:00:00Z");
        canceller.discharge(patient, at);

        var order = inOrder(gate, plans, tasks);
        order.verify(gate).lockAndRecordDischarge(patient, at);
        order.verify(plans).lockActiveByPatientId(patient);
        order.verify(tasks).lockByPatientIdAndStatusIn(eq(patient), any());
    }

    @Test
    void anEventWithoutAPatientIdIsRejectedForTheDeadLetterTopic() throws Exception {
        ObjectMapper json = new ObjectMapper();
        assertThatThrownBy(() -> PatientDischargedConsumer.patientIdOf(json.readTree("{\"wardId\":\"x\"}"), "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PatientDischargedConsumer.patientIdOf(json.readTree("{\"patientPublicId\":\"bad\"}"), "k"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(PatientDischargedConsumer.patientIdOf(json.readTree("{\"patientPublicId\":\"" + patient + "\"}"), "k"))
                .isEqualTo(patient);
    }
}
