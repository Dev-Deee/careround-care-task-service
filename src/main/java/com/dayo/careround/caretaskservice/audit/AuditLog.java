package com.dayo.careround.caretaskservice.audit;

import java.sql.SQLException;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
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
 * One exception: an emergency is never refused because its entry cannot be written.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditLog {

    static final long LOCK = 0x4155444954L; // "AUDIT"; per database, and each service has its own

    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final Clock clock;

    public void add(AuditEntry entry) {
        add(entry, false);
    }

    /** emergency: the change goes ahead even if its entries cannot be written. They are kept aside and added late. */
    public void add(AuditEntry entry, boolean emergency) {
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
        pending.emergency |= emergency;
    }

    private void writeTheChange() { // not named flush: Pending inherits one that does nothing
        // The change itself first: Hibernate would otherwise take its row locks after the audit lock.
        try {
            entityManager.flush();
        } catch (RuntimeException e) { // as a repository would report it: a broken unique rule is a 409, not a 500
            DataAccessException known = new HibernateJpaDialect().translateExceptionIfPossible(e);
            throw known == null ? e : known;
        }
    }

    // A failed statement ends a Postgres transaction for good, unless it goes back to a savepoint.
    private String appendOrKeep(List<AuditEntry> entries) {
        jdbc.execute("savepoint audit_entries");
        try {
            jdbc.execute("set local statement_timeout = '3s'");
            append(entries, "2s");
            jdbc.execute("set local statement_timeout = 0");
            jdbc.execute("release savepoint audit_entries");
            return null;
        } catch (RuntimeException e) {
            jdbc.execute("rollback to savepoint audit_entries"); // also undoes the two time limits
            return keep(entries, cause(e));
        }
    }

    private String keep(List<AuditEntry> entries, String cause) {
        Timestamp now = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
        String what = entries.stream().map(e -> "%s %s %s, patient %s, by %s, ward %s (%s), at %s".formatted(e.getAction(), e.getResourceType(),
                e.getResourceId(), e.getPatientId(), e.getActorId(), e.getWardContext(), e.getWardCheck(), now.toInstant())).toList().toString();
        try {
            for (AuditEntry e : entries) {
                jdbc.update("insert into audit_missed_entries (id, occurred_at, actor_id, actor_role, action, resource_type, resource_id, patient_id, "
                                + "ward_context, ward_check, reason, cause) values (?,?,?,?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID(), now, e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(), e.getResourceId(),
                        e.getPatientId(), e.getWardContext(), e.getWardCheck().name(), e.getReason(), cause);
            }
            return "AUDIT an emergency went ahead WITHOUT its entry (%s). Kept, and added late: %s".formatted(cause, what);
        } catch (RuntimeException e) {
            jdbc.execute("rollback to savepoint audit_entries");
            return "AUDIT an emergency went ahead WITHOUT its entry (%s), and it could NOT be kept either (%s). This line is the only record: %s"
                    .formatted(cause, cause(e), what);
        }
    }

    // The kind of failure only: a database message can quote the row.
    static String cause(Throwable e) {
        String state = null;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) state = sql.getSQLState();
        }
        return e.getClass().getSimpleName() + (state == null ? "" : " " + state);
    }

    // In the transaction of the caller. Waiting is limited: whoever holds the lock may be stuck, and so would everybody else be.
    void append(List<AuditEntry> entries, String patience) {
        jdbc.execute("set local lock_timeout = '" + patience + "'");
        jdbc.query("select pg_advisory_xact_lock(?)", rs -> { }, LOCK);
        jdbc.execute("set local lock_timeout = 0");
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
                            + "ward_context, ward_check, reason, previous_hash, entry_hash, occurred_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    e.getSeq(), Timestamp.from(e.getTimestamp()), e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(),
                    e.getResourceId(), e.getPatientId(), e.getWardContext(), e.getWardCheck().name(), e.getReason(), e.getPreviousHash(), e.getEntryHash(),
                    e.getOccurredAt() == null ? null : Timestamp.from(e.getOccurredAt()));
            last = e;
        }
    }

    private final class Pending implements TransactionSynchronization {
        private final List<AuditEntry> entries = new ArrayList<>();
        private boolean emergency;
        private String missed;

        @Override
        public void beforeCommit(boolean readOnly) {
            writeTheChange();
            if (emergency) missed = appendOrKeep(entries);
            else append(entries, "5s");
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
            if (missed != null && status == STATUS_COMMITTED) log.error(missed);
            TransactionSynchronizationManager.unbindResourceIfPossible(AuditLog.this);
        }
    }
}
