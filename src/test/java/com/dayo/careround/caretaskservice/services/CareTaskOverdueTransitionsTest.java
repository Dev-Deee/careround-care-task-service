package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.CareTask;
import com.dayo.careround.caretaskservice.data.models.MedicationDetails;
import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskStatus;
import com.dayo.careround.caretaskservice.data.repositories.*;
import com.dayo.careround.caretaskservice.dto.request.CancelCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.request.RefuseCareTaskRequest;
import com.dayo.careround.caretaskservice.exception.InvalidTaskStateException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// OVERDUE keeps the work deliverable: it can be claimed and completed; a late order can also be refused.
class CareTaskOverdueTransitionsTest {

    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    private final OutboxEventRepository outbox = mock(OutboxEventRepository.class);
    private final MedicationDetailsRepository details = mock(MedicationDetailsRepository.class);
    private final OverdueScheduler scheduler = mock(OverdueScheduler.class);
    private final CareTaskService service = new CareTaskService(tasks, mock(TaskTypeDefinitionRepository.class), outbox,
            mock(CarePlanRepository.class), mock(PatientLookupClient.class), new ObjectMapper(), new MedicationRule(details), scheduler, mock(PatientGate.class), mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class), mock(MedicationDetailsRepository.class), mock(com.dayo.careround.caretaskservice.data.repositories.CareTaskMoveRepository.class));

    private CareTask overdue(UUID assignee) {
        CareTask t = new CareTask();
        t.setId(UUID.randomUUID());
        t.setPatientId(UUID.randomUUID());
        t.setType(new TaskTypeDefinition());
        t.setOrigin(CareTaskOrigin.DOCTOR_ORDER);
        t.setStatus(CareTaskStatus.OVERDUE);
        t.setAssignedNurseId(assignee);
        t.setCreatedBy(UUID.randomUUID());
        t.setDeadline(Instant.now().minusSeconds(60));
        t.setUndoWindowExpiresAt(Instant.now());
        when(tasks.findByPublicId(t.getPublicId())).thenReturn(Optional.of(t));
        when(tasks.findForUpdateByPublicId(t.getPublicId())).thenReturn(Optional.of(t));
        when(details.findByCareTaskId(t.getId())).thenReturn(Optional.empty());
        return t;
    }

    @Test
    void overdueUnassignedTaskCanBeClaimedAndStaysOverdue() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(null);
        service.claimOrStart(t.getPublicId(), nurse);
        assertEquals(nurse, t.getAssignedNurseId());
        assertEquals(CareTaskStatus.OVERDUE, t.getStatus());
    }

    @Test
    void overdueTaskCompletesLateAndStillPublishesMedicationAdministered() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(nurse);
        MedicationDetails md = new MedicationDetails();
        md.setDrugName("Paracetamol");
        md.setAmount(BigDecimal.ONE);
        when(details.findByCareTaskId(t.getId())).thenReturn(Optional.of(md));
        service.complete(t.getPublicId(), nurse);
        assertEquals(CareTaskStatus.COMPLETED, t.getStatus());
        assertNotNull(t.getCompletedAt());
        ArgumentCaptor<OutboxEvent> ev = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox, times(2)).save(ev.capture());
        assertEquals(java.util.List.of("MEDICATION_ADMINISTERED", "TASK_COMPLETED"),
                ev.getAllValues().stream().map(OutboxEvent::getEventType).toList());
        verify(scheduler).removeAfterCommit(t.getPublicId());
    }

    @Test
    void overdueTaskPublishesTaskCompletedWithIdsOnly() throws Exception {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(nurse);
        t.setWardId(UUID.randomUUID());
        service.complete(t.getPublicId(), nurse);
        ArgumentCaptor<OutboxEvent> ev = ArgumentCaptor.forClass(OutboxEvent.class);
        verify(outbox).save(ev.capture());
        assertEquals("TASK_COMPLETED", ev.getValue().getEventType());
        assertEquals("task-completed-" + t.getId(), ev.getValue().getIdempotencyKey());
        var payload = new ObjectMapper().readTree(ev.getValue().getPayload());
        assertEquals(t.getPublicId().toString(), payload.get("taskPublicId").asText());
        assertEquals(nurse.toString(), payload.get("completedBy").asText());
        assertEquals(t.getCompletedAt().toString(), payload.get("occurredAt").asText());
        assertEquals(5, payload.size());
    }

    @Test
    void aClaimedOverdueTaskStillPublishesTaskCompleted() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(null);
        service.claimOrStart(t.getPublicId(), nurse);
        service.complete(t.getPublicId(), nurse);
        verify(outbox).save(argThat(e -> e.getEventType().equals("TASK_COMPLETED")));
    }

    @Test
    void aTaskCompletedOnTimePublishesNoTaskCompleted() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(nurse);
        t.setStatus(CareTaskStatus.IN_PROGRESS);
        service.complete(t.getPublicId(), nurse);
        verify(outbox, never()).save(any());
    }

    @Test
    void aRejectedCompletionPublishesNothing() {
        CareTask t = overdue(UUID.randomUUID());
        assertThrows(InvalidTaskStateException.class, () -> service.complete(t.getPublicId(), UUID.randomUUID()));
        verify(outbox, never()).save(any());
    }

    @Test
    void overdueTaskCompletedByAnotherNurseIsRejected() {
        CareTask t = overdue(UUID.randomUUID());
        assertThrows(InvalidTaskStateException.class, () -> service.complete(t.getPublicId(), UUID.randomUUID()));
    }

    @Test
    void anOverdueTaskCanBeRefusedAndLeavesTheTimer() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(nurse);
        service.refuse(t.getPublicId(), nurse, new RefuseCareTaskRequest("unsafe", null));
        assertEquals(CareTaskStatus.REFUSED, t.getStatus());
        verify(scheduler).removeAfterCommit(t.getPublicId());
    }

    @Test
    void medicationRuleNeedsADoctorOrderAndDetails() {
        MedicationRule rule = new MedicationRule(details);
        CareTask t = overdue(null);
        assertFalse(rule.isMedication(t));
        when(details.findByCareTaskId(t.getId())).thenReturn(Optional.of(new MedicationDetails()));
        assertTrue(rule.isMedication(t));
        t.setOrigin(CareTaskOrigin.NURSING_CARE_PLAN);
        assertFalse(rule.isMedication(t)); // details only count on a doctor order
    }

    @Test
    void completeTakesTheRowLockAndACancelledTaskCannotBeCompleted() {
        UUID nurse = UUID.randomUUID();
        CareTask t = overdue(nurse);
        t.setStatus(CareTaskStatus.CANCELLED); // the discharge cancellation committed first
        assertThrows(InvalidTaskStateException.class, () -> service.complete(t.getPublicId(), nurse));
        verify(tasks).findForUpdateByPublicId(t.getPublicId());
        verify(tasks, never()).findByPublicId(t.getPublicId());
    }

    @Test
    void cancellingOrRetractingAnOverdueTaskPublishesTaskCancelledWithIdsOnly() throws Exception {
        for (boolean retract : new boolean[]{false, true}) {
            clearInvocations(outbox);
            CareTask t = overdue(null);
            t.setWardId(UUID.randomUUID());
            t.setUndoWindowExpiresAt(Instant.now().plusSeconds(10));
            if (retract) service.retract(t.getPublicId(), t.getCreatedBy());
            else assertEquals("free text about the patient",
                    service.cancel(t.getPublicId(), t.getCreatedBy(), new CancelCareTaskRequest("free text about the patient")).cancellationReason());

            ArgumentCaptor<OutboxEvent> ev = ArgumentCaptor.forClass(OutboxEvent.class);
            verify(outbox).save(ev.capture());
            assertEquals("TASK_CANCELLED", ev.getValue().getEventType());
            assertEquals("task-cancelled-" + t.getId(), ev.getValue().getIdempotencyKey());
            var payload = new ObjectMapper().readTree(ev.getValue().getPayload());
            assertEquals(t.getPublicId().toString(), payload.get("taskPublicId").asText());
            assertEquals(t.getPatientId().toString(), payload.get("patientId").asText());
            assertEquals(t.getCreatedBy().toString(), payload.get("cancelledBy").asText());
            assertEquals(5, payload.size()); // no reason
        }
    }

    @Test
    void aTaskCancelledOrRetractedOnTimePublishesNothing() {
        CareTask a = overdue(null), b = overdue(null);
        a.setStatus(CareTaskStatus.PENDING);
        b.setStatus(CareTaskStatus.PENDING);
        b.setUndoWindowExpiresAt(Instant.now().plusSeconds(10));
        service.cancel(a.getPublicId(), a.getCreatedBy(), new CancelCareTaskRequest("x"));
        service.retract(b.getPublicId(), b.getCreatedBy());
        verify(outbox, never()).save(any());
    }
}
