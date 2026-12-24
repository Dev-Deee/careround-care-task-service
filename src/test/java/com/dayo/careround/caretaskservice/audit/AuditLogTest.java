package com.dayo.careround.caretaskservice.audit;

import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.time.Clock;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** What happens when an entry cannot be written. With a real database: the live checks. */
@ExtendWith(OutputCaptureExtension.class)
class AuditLogTest {

    private static final String CHAIN = "insert into audit_log_entries", KEPT = "insert into audit_missed_entries";
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final EntityManager entities = mock(EntityManager.class);
    private final AuditLog auditLog = new AuditLog(jdbc, entities, Clock.systemUTC());

    @BeforeEach
    void begin() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        AuditEntry head = new AuditEntry();
        head.setSeq(0L);
        when(jdbc.query(startsWith("select seq"), any(ResultSetExtractor.class))).thenReturn(head);
    }

    @AfterEach
    void end() {
        TransactionSynchronizationManager.clear();
        TransactionSynchronizationManager.unbindResourceIfPossible(auditLog);
    }

    private void commit(boolean emergency) {
        AuditEntry e = new AuditEntry();
        e.setActorRole("NURSE");
        e.setAction("DECLARE");
        e.setResourceType("EMERGENCY");
        e.setPatientId(UUID.randomUUID());
        e.setWardCheck(WardCheck.IN_WARD);
        e.setReason("typed by somebody");
        auditLog.add(e, emergency);
        auditLog.add(e, false); // one emergency entry is enough for the whole transaction
        var all = TransactionSynchronizationManager.getSynchronizations();
        all.forEach(s -> s.beforeCommit(false));
        all.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
    }

    private void refuse(String table) {
        when(jdbc.update(startsWith(table), any(Object[].class)))
                .thenThrow(new DataAccessResourceFailureException("quotes the row", new SQLException("quotes the row", "42501")));
    }

    @Test
    void anEmergencyGoesAheadAndItsEntriesAreKept(CapturedOutput output) {
        refuse(CHAIN);
        commit(true);
        InOrder order = inOrder(entities, jdbc);
        order.verify(entities).flush();
        order.verify(jdbc).execute("savepoint audit_entries");
        order.verify(jdbc).update(startsWith(CHAIN), any(Object[].class));
        order.verify(jdbc).execute("rollback to savepoint audit_entries");
        order.verify(jdbc, times(2)).update(startsWith(KEPT), any(Object[].class));
        assertThat(output).contains("ERROR").contains("WITHOUT its entry (DataAccessResourceFailureException 42501). Kept").doesNotContain("quotes").doesNotContain("typed by");
    }

    @Test
    void itGoesAheadEvenIfTheyCannotBeKept(CapturedOutput output) {
        refuse(CHAIN);
        refuse(KEPT);
        commit(true);
        verify(jdbc, times(2)).execute("rollback to savepoint audit_entries");
        assertThat(output).contains("This line is the only record").contains("DECLARE EMERGENCY");
    }

    @Test
    void everyOtherChangeIsRefused(CapturedOutput output) {
        refuse(CHAIN);
        assertThatThrownBy(() -> commit(false)).isInstanceOf(DataAccessResourceFailureException.class);
        verify(jdbc, never()).update(startsWith(KEPT), any(Object[].class));
        assertThat(output).doesNotContain("AUDIT");
    }

    @Test
    void theChangeItselfFailingIsNotCoveredUp() {
        doThrow(new IllegalStateException("the change")).when(entities).flush();
        assertThatThrownBy(() -> commit(true)).hasMessage("the change");
        verify(jdbc, never()).execute(anyString());
    }

    @Test
    void whenItWorksNothingIsKeptAside() {
        commit(true);
        verify(jdbc, times(2)).update(startsWith(CHAIN), any(Object[].class));
        verify(jdbc, never()).update(startsWith(KEPT), any(Object[].class));
        verify(jdbc).execute("release savepoint audit_entries");
    }

    private long tries() {
        return mockingDetails(jdbc).getInvocations().stream().filter(c -> c.getMethod().getName().equals("query") && c.getArgument(0).toString().contains("advisory")).count();
    }

    @Test
    void whenTheLogIsSilentOnlyTheFirstWaitsForIt() {
        when(jdbc.query(startsWith("select seq"), any(ResultSetExtractor.class)))
                .thenThrow(new QueryTimeoutException("x", new SQLException("x", "57014")));
        AuditEntry e = new AuditEntry();
        for (int i = 0; i < 3; i++) assertThatThrownBy(() -> auditLog.append(List.of(e))).isInstanceOf(DataAccessException.class);
        assertThat(tries()).isEqualTo(1);
        commit(true); // an emergency does not wait for it either
        assertThat(tries()).isEqualTo(1);
        verify(jdbc, times(2)).update(startsWith(KEPT), any(Object[].class));
    }

    @Test
    void aRefusalIsNotSilence() {
        refuse(CHAIN);
        AuditEntry e = new AuditEntry();
        e.setActorRole("NURSE");
        e.setAction("X");
        e.setResourceType("Y");
        e.setWardCheck(WardCheck.IN_WARD);
        for (int i = 0; i < 3; i++) assertThatThrownBy(() -> auditLog.append(List.of(e))).isInstanceOf(DataAccessException.class);
        assertThat(tries()).isEqualTo(3);
    }

    @Test
    void everyWayOfWaitingIsLimited() {
        refuse(CHAIN);
        commit(true);
        InOrder order = inOrder(jdbc);
        order.verify(jdbc).execute("set local lock_timeout = '2s'");
        order.verify(jdbc).execute("set local statement_timeout = '3s'");
        order.verify(jdbc).update(startsWith(CHAIN), any(Object[].class));
        order.verify(jdbc).execute("rollback to savepoint audit_entries");
        order.verify(jdbc).execute("set local statement_timeout = '3s'"); // the rollback undid it
        order.verify(jdbc, times(2)).update(startsWith(KEPT), any(Object[].class));
        order.verify(jdbc).execute("set local statement_timeout = 0");
    }
}
