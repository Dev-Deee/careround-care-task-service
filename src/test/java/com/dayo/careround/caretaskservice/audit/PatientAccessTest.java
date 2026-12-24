package com.dayo.careround.caretaskservice.audit;

import com.dayo.careround.caretaskservice.security.CareRoundPrincipal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PatientAccessTest {

    private final AuditLog log = mock(AuditLog.class);
    private final Clock clock = mock(Clock.class);
    private final PatientAccess access = new PatientAccess(log, new TransactionTemplate(mock(PlatformTransactionManager.class)), clock);
    private final UUID home = UUID.randomUUID(), other = UUID.randomUUID(), patient = UUID.randomUUID(), caller = UUID.randomUUID();
    private Instant now = Instant.parse("2026-01-01T10:00:00Z");

    @BeforeEach
    void setUp() {
        when(clock.instant()).thenAnswer(i -> now);
        request(null);
        signIn("NURSE", home);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
    }

    private void request(String reason) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (reason != null) request.addHeader(PatientAccess.HEADER, reason);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private void signIn(String role, UUID ward) {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(new CareRoundPrincipal(caller, role, null, ward), null));
    }

    private List<AuditEntry> written() {
        ArgumentCaptor<AuditEntry> all = ArgumentCaptor.forClass(AuditEntry.class);
        verify(log, atLeast(0)).add(all.capture(), anyBoolean());
        return all.getAllValues();
    }

    private AuditEntry last() {
        return written().getLast();
    }

    @Test
    void theOwnWardNeedsNoReasonAndIsNotFlagged() {
        request("a reason nobody asked for");
        access.open(patient, home);
        access.wrote("UPDATE", "THING", null, patient);
        assertThat(last()).extracting(AuditEntry::getWardCheck, AuditEntry::getReason, AuditEntry::getActorId, AuditEntry::getWardContext)
                .containsExactly(WardCheck.IN_WARD, null, caller, home);
    }

    @Test
    void anotherWardIsRefusedWithoutAReasonAndNothingIsRecorded() {
        for (String reason : new String[]{null, "", "    ", "abcd", " abcd ", "x".repeat(501)}) {
            request(reason);
            assertThatThrownBy(() -> access.open(patient, other)).isInstanceOf(ReasonRequiredException.class);
            assertThatThrownBy(() -> access.readWard("THING", other)).isInstanceOf(ReasonRequiredException.class);
        }
        assertThat(written()).isEmpty();
    }

    @Test
    void anotherWardWithAReasonIsAllowedAndFlagged() {
        request("  covering\ttonight ");
        access.open(patient, other);
        access.wrote("UPDATE", "THING", null, patient);
        assertThat(last()).extracting(AuditEntry::getWardCheck, AuditEntry::getReason).containsExactly(WardCheck.OUT_OF_WARD, "covering tonight");
    }

    @Test
    void anAdminBelongsToNoWard() {
        signIn("ADMIN", null);
        assertThatThrownBy(() -> access.open(patient, home)).isInstanceOf(ReasonRequiredException.class);
        signIn("ADMIN", home); // a ward in the token changes nothing
        assertThatThrownBy(() -> access.open(patient, home)).isInstanceOf(ReasonRequiredException.class);
    }

    @Test
    void anUnknownWardIsAllowedWithoutAReasonAndFlagged() {
        access.open(patient, null);
        access.read("THING", null, patient);
        assertThat(last().getWardCheck()).isEqualTo(WardCheck.WARD_UNKNOWN);
        assertThat(last().getWardCheck().flagged()).isTrue();
    }

    @Test
    void anEmergencyNeedsNoReasonButIsRecordedAsOutOfWard() {
        access.openWithoutReason(patient, other);
        access.wrote("DECLARE", "EMERGENCY", null, patient);
        assertThat(last()).extracting(AuditEntry::getWardCheck, AuditEntry::getReason).containsExactly(WardCheck.OUT_OF_WARD, null);
    }

    @Test
    void anEmergencyNoteCarriesAReasonOfItsOwnUnlessOneWasTyped() {
        access.openForActiveEmergency(patient, other);
        access.wrote("CREATE", "NOTE", null, patient);
        assertThat(last().getReason()).isEqualTo(PatientAccess.ACTIVE_EMERGENCY);
        request("called to help");
        access.openForActiveEmergency(patient, other);
        access.wrote("CREATE", "NOTE", null, patient);
        assertThat(last().getReason()).isEqualTo("called to help");
        access.openForActiveEmergency(patient, home);
        access.wrote("CREATE", "NOTE", null, patient);
        assertThat(last()).extracting(AuditEntry::getWardCheck, AuditEntry::getReason).containsExactly(WardCheck.IN_WARD, null);
    }

    @Test
    void withTheSettingOffNoReasonIsNeededButItIsStillFlagged() {
        ReflectionTestUtils.setField(access, "requireReason", false);
        access.open(patient, other);
        access.read("THING", null, patient);
        access.readWard("THING", other);
        assertThat(written()).hasSize(2).allMatch(e -> e.getWardCheck() == WardCheck.OUT_OF_WARD && e.getReason() == null);
    }

    @Test
    void readsInTheOwnWardAreRecordedOnceAQuarterOfAnHourAndEveryReadOutsideIt() {
        access.open(patient, home);
        for (int i = 0; i < 3; i++) access.read("THING", null, patient);
        assertThat(written()).singleElement().extracting(AuditEntry::getAction, AuditEntry::getPatientId).containsExactly("VIEW_WARD", null);
        access.read("OTHER", null, patient);
        assertThat(written()).hasSize(2);
        now = now.plusSeconds(15 * 60);
        access.read("THING", null, patient);
        assertThat(written()).hasSize(3);
        request("covering tonight");
        access.open(patient, other);
        for (int i = 0; i < 3; i++) access.read("THING", null, patient);
        assertThat(written()).hasSize(6);
        assertThat(last()).extracting(AuditEntry::getAction, AuditEntry::getPatientId).containsExactly("VIEW", patient);
    }

    @Test
    void aReadThatCouldNotBeRecordedIsNotForgotten() {
        access.open(patient, home);
        doThrow(new IllegalStateException("database away")).doNothing().when(log).add(any(), anyBoolean());
        assertThatThrownBy(() -> access.read("THING", null, patient)).isInstanceOf(IllegalStateException.class);
        access.read("THING", null, patient);
        verify(log, times(2)).add(any(), anyBoolean());
    }

    @Test
    void timedJobsAndEventsAreTheSystem() {
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        access.wrote("CANCEL", "THING", null, patient);
        assertThat(last()).extracting(AuditEntry::getActorRole, AuditEntry::getActorId, AuditEntry::getWardCheck).containsExactly("SYSTEM", null, WardCheck.SYSTEM);
    }

    @Test
    void workOfTheSystemGoesAheadWithoutItsEntryButNeverThatOfAPerson() {
        access.wroteWard("COMPLETE", "ROUND", null, home);
        access.wrote("UPDATE", "THING", null, patient); // a request that forgot to open the patient
        access.open(patient, null); // the ward could not be found out
        access.wrote("UPDATE", "THING", null, patient);
        verify(log, times(3)).add(any(), eq(false));
        verify(log, never()).add(any(), eq(true));
        RequestContextHolder.resetRequestAttributes();
        SecurityContextHolder.clearContext();
        access.wrote("OVERDUE", "CARE_TASK", null, patient);
        access.wroteWard("COMPLETE", "ROUND", null, home);
        verify(log, times(2)).add(any(), eq(true));
        verify(log, times(3)).add(any(), eq(false));
    }

    @Test
    void aRequestThatForgotToOpenThePatientIsShownForReview() {
        access.wrote("UPDATE", "THING", null, patient);
        assertThat(last().getWardCheck()).isEqualTo(WardCheck.WARD_UNKNOWN);
    }

    @Test
    void onlyAnEmergencyGoesAheadWithoutItsEntry() {
        access.openForEmergency(patient, other);
        access.wrote("DECLARE", "EMERGENCY", null, patient);
        access.read("EMERGENCY", null, patient);
        access.openForActiveEmergency(patient, home);
        access.wrote("CREATE", "NOTE", null, patient);
        verify(log, times(3)).add(any(), eq(true));
        access.openWithoutReason(patient, home);
        access.wrote("DISCHARGE", "PATIENT", null, patient);
        access.open(patient, home);
        access.wrote("CREATE", "NOTE", null, patient);
        verify(log, times(2)).add(any(), eq(false));
    }
}
