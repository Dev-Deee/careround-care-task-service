package com.dayo.careround.caretaskservice.audit;

import org.springframework.dao.DataAccessException;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds entries to the chain in the caller's transaction: no entry, no change. They are written just before the commit,
 * under one lock for the whole service, so two writers can never continue from the same entry. That lock is the last one
 * a transaction takes, so it cannot deadlock with the locks on patients, rounds, reviews or tasks.
 */
@Component
@RequiredArgsConstructor
public class AuditLog {

    static final long LOCK = 0x4155444954L; // "AUDIT"; per database, and each service has its own

    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final Clock clock;

    public void add(AuditEntry entry) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("An audit entry needs the transaction of the change it records");
        }
        Pending pending = (Pending) TransactionSynchronizationManager.getResource(this);
        if (pending == null) {
            pending = new Pending();
            TransactionSynchronizationManager.bindResource(this, pending);
            TransactionSynchronizationManager.registerSynchronization(pending);
        }
        pending.entries.add(entry);
    }

    private void append(List<AuditEntry> entries) {
        // The change itself first: Hibernate would otherwise take its row locks after the audit lock.
        try {
            entityManager.flush();
        } catch (RuntimeException e) { // as a repository would report it: a broken unique rule is a 409, not a 500
            DataAccessException known = new HibernateJpaDialect().translateExceptionIfPossible(e);
            throw known == null ? e : known;
        }
        jdbc.query("select pg_advisory_xact_lock(?)", rs -> { }, LOCK);
        // A statement of its own, after the lock: it sees what the previous holder committed.
        AuditEntry last = jdbc.query("select seq, entry_hash from audit_log_entries order by seq desc limit 1", rs -> {
            AuditEntry head = new AuditEntry();
            head.setSeq(0L);
            if (rs.next()) {
                head.setSeq(rs.getLong(1));
                head.setEntryHash(rs.getString(2));
            }
            return head;
        });
        for (AuditEntry e : entries) {
            e.setSeq(last.getSeq() + 1);
            e.setPreviousHash(last.getEntryHash());
            e.setTimestamp(clock.instant().truncatedTo(ChronoUnit.MICROS));
            e.setEntryHash(AuditHash.of(e));
            jdbc.update("insert into audit_log_entries (seq, timestamp, actor_id, actor_role, action, resource_type, resource_id, patient_id, "
                            + "ward_context, ward_check, reason, previous_hash, entry_hash) values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    e.getSeq(), Timestamp.from(e.getTimestamp()), e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(),
                    e.getResourceId(), e.getPatientId(), e.getWardContext(), e.getWardCheck().name(), e.getReason(), e.getPreviousHash(), e.getEntryHash());
            last = e;
        }
    }

    private final class Pending implements TransactionSynchronization {
        private final List<AuditEntry> entries = new ArrayList<>();

        @Override
        public void beforeCommit(boolean readOnly) {
            append(entries);
        }

        @Override
        public void suspend() {
            TransactionSynchronizationManager.unbindResourceIfPossible(AuditLog.this);
        }

        @Override
        public void resume() {
            TransactionSynchronizationManager.bindResource(AuditLog.this, this);
        }

        @Override
        public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(AuditLog.this);
        }
    }
}
