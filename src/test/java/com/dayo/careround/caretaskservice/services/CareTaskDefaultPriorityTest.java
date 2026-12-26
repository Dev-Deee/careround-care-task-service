package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.TaskTypeDefinition;
import com.dayo.careround.caretaskservice.data.models.enums.CareTaskOrigin;
import com.dayo.careround.caretaskservice.data.models.enums.PriorityLevel;
import com.dayo.careround.caretaskservice.data.repositories.*;
import com.dayo.careround.caretaskservice.dto.request.CreateCareTaskRequest;
import com.dayo.careround.caretaskservice.dto.response.CareTaskResponse;
import com.dayo.careround.caretaskservice.exception.BadRequestException;
import com.dayo.careround.caretaskservice.grpc.PatientLookupClient;
import com.dayo.careround.caretaskservice.overdue.OverdueScheduler;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

// FR-2.3: a care task created without any priority takes its task type's default.
class CareTaskDefaultPriorityTest {

    private final CareTaskRepository tasks = mock(CareTaskRepository.class);
    private final TaskTypeDefinitionRepository types = mock(TaskTypeDefinitionRepository.class);
    private final PatientLookupClient patients = mock(PatientLookupClient.class);
    private final CareTaskService service = new CareTaskService(tasks, types, mock(OutboxEventRepository.class),
            mock(CarePlanRepository.class), patients, new ObjectMapper(),
            new MedicationRule(mock(MedicationDetailsRepository.class)), mock(OverdueScheduler.class), mock(PatientGate.class), mock(com.dayo.careround.caretaskservice.audit.PatientAccess.class), mock(MedicationDetailsRepository.class), mock(com.dayo.careround.caretaskservice.data.repositories.CareTaskMoveRepository.class));

    private final TaskTypeDefinition type = new TaskTypeDefinition();

    @BeforeEach
    void setUp() {
        type.setId(UUID.randomUUID());
        type.setName("VITALS");
        type.setDefaultPriority(3);
        when(types.findById(type.getId())).thenReturn(Optional.of(type));
        when(patients.wardOf(any())).thenReturn(UUID.randomUUID());
        when(tasks.save(any())).thenAnswer(i -> i.getArgument(0));
    }

    private CreateCareTaskRequest request(Integer priority, PriorityLevel level) {
        Instant now = Instant.now();
        return new CreateCareTaskRequest(UUID.randomUUID(), type.getId(), priority, CareTaskOrigin.NURSING_CARE_PLAN,
                null, null, now, now.plusSeconds(3600), level);
    }

    @Test
    void noPriorityTakesTheTypeDefault() {
        CareTaskResponse r = service.create(UUID.randomUUID(), "NURSE", request(null, null));
        assertEquals(3, r.priority());
        assertEquals(PriorityLevel.HIGH, r.priorityLevel());
    }

    @Test
    void explicitLevelWinsOverTheTypeDefault() {
        CareTaskResponse r = service.create(UUID.randomUUID(), "NURSE", request(null, PriorityLevel.LOW));
        assertEquals(1, r.priority());
        assertEquals(PriorityLevel.LOW, r.priorityLevel());
    }

    @Test
    void explicitLegacyIntWinsOverTheTypeDefault() {
        CareTaskResponse r = service.create(UUID.randomUUID(), "NURSE", request(2, null));
        assertEquals(PriorityLevel.MEDIUM, r.priorityLevel());
    }

    @Test
    void disagreeingPairIsStillRejected() {
        assertThrows(BadRequestException.class,
                () -> service.create(UUID.randomUUID(), "NURSE", request(1, PriorityLevel.HIGH)));
    }
}
