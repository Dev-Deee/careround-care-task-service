package com.dayo.careround.caretaskservice.audit;

import io.grpc.Status;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PatientWardsTest {

    private final PatientWards wards = spy(new PatientWards());
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), ward = UUID.randomUUID(), stored = UUID.randomUUID();

    private Map<UUID, UUID> missing() {
        Map<UUID, UUID> map = new LinkedHashMap<>();
        map.put(a, null);
        map.put(b, stored);
        map.put(c, null);
        return map;
    }

    @Test
    void anUnknownPatientDoesNotStopTheOthers() {
        doReturn(null).when(wards).ask(a);
        doReturn(ward).when(wards).ask(c);
        var map = missing();
        wards.complete(map);
        assertThat(map).containsEntry(a, null).containsEntry(b, stored).containsEntry(c, ward);
        verify(wards, never()).ask(b);
    }

    @Test
    void afterAFailureNobodyElseWaits() {
        doThrow(Status.UNAVAILABLE.asRuntimeException()).when(wards).ask(a);
        var map = missing();
        wards.complete(map);
        assertThat(map).containsEntry(a, null).containsEntry(c, null);
        verify(wards, never()).ask(c);
        assertThat(wards.wardOf(a)).isNull();
    }
}
