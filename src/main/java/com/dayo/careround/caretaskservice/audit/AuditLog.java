package com.dayo.careround.caretaskservice.audit;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.dao.DataAccessResourceFailureException;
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
 * Two exceptions are never refused because their entry cannot be written: an emergency, and work of the system itself.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditLog {

    static final long LOCK = 0x4155444954L; // "AUDIT"; per database, and each service has its own

    private final JdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final Clock clock;
    private static final Long ANSWERS = Long.MIN_VALUE;
    private static final Duration TRY_AGAIN = Duration.ofSeconds(5);
    private final AtomicReference<Long> silentSince = new AtomicReference<>(ANSWERS);

    public void add(AuditEntry entry) {
        add(entry, false);
    }

    /** goesAhead: the change is made even if its entries cannot be written. They are kept aside and added late. */
    public void add(AuditEntry entry, boolean goesAhead) {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("An audit entry needs the transaction of the change it records");
        }
        Pending pending = (Pending) TransactionSynchronizationManager.getResource(this);
        if (pending == null) {
            pending = new Pending();
            TransactionSynchronizationManager.bindResource(this, pending);
            TransactionSynchronizationManager.registerSynchronization(pending);
        }
        entry.setTimestamp(clock.instant().truncatedTo(ChronoUnit.MICROS)); // in case it is added late: when it happened
        pending.entries.add(entry);
        pending.goesAhead |= goesAhead;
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
        List<Instant> happened = entries.stream().map(AuditEntry::getTimestamp).toList(); // writing them sets the time they were added
        jdbc.execute("savepoint audit_entries");
        try {
            append(entries);
            jdbc.execute("release savepoint audit_entries");
            return null;
        } catch (RuntimeException e) {
            jdbc.execute("rollback to savepoint audit_entries"); // also undoes the time limits
            for (int i = 0; i < entries.size(); i++) entries.get(i).setTimestamp(happened.get(i));
            return keep(entries, cause(e));
        }
    }

    private String keep(List<AuditEntry> entries, String cause) {
        String what = entries.stream().map(e -> "%s %s %s, patient %s, by %s %s, ward %s (%s), reason %s, at %s".formatted(e.getAction(), e.getResourceType(),
                e.getResourceId(), e.getPatientId(), e.getActorRole(), e.getActorId(), e.getWardContext(), e.getWardCheck(),
                e.getReason() == null ? "none" : "given", e.getTimestamp())).toList().toString();
        try {
            limitWaiting();
            int position = 0;
            for (AuditEntry e : entries) {
                jdbc.update("insert into audit_missed_entries (id, occurred_at, actor_id, actor_role, action, resource_type, resource_id, patient_id, "
                                + "ward_context, ward_check, reason, cause, position) values (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID(), Timestamp.from(e.getTimestamp()), e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(), e.getResourceId(),
                        e.getPatientId(), e.getWardContext(), e.getWardCheck().name(), e.getReason(), cause, position++);
            }
            waitAsBefore();
            return "AUDIT a change that must not wait went ahead WITHOUT its entry (%s). Kept, and added late: %s".formatted(cause, what);
        } catch (RuntimeException e) {
            jdbc.execute("rollback to savepoint audit_entries");
            // At once, not after the commit: nothing else would be left if the service stopped in between.
            log.error("AUDIT a change that must not wait goes ahead WITHOUT its entry ({}), and it could NOT be kept either ({}). This line is the only record: {}",
                    cause, cause(e), what);
            return null;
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

    /** In the transaction of the caller, and never for long: that transaction holds locks and a connection emergencies need too. */
    void append(List<AuditEntry> entries) {
        if (!mayTry()) throw new DataAccessResourceFailureException("The audit log did not answer a moment ago");
        try {
            write(entries);
            silentSince.set(ANSWERS);
        } catch (RuntimeException e) {
            // 55P03 waited too long for a lock, 57014 a statement ran too long.
            if (cause(e).matches(".* (55P03|57014)")) silentSince.set(System.nanoTime());
            throw e;
        }
    }

    // After it was silent once, one request every five seconds tries again; the others fail at once instead of waiting in a queue.
    private boolean mayTry() {
        Long since = silentSince.get();
        if (since.equals(ANSWERS)) return true;
        long now = System.nanoTime();
        return now - since > TRY_AGAIN.toNanos() && silentSince.compareAndSet(since, now);
    }

    void limitWaiting() {
        jdbc.execute("set local lock_timeout = '2s'");
        jdbc.execute("set local statement_timeout = '3s'");
    }

    private void waitAsBefore() {
        jdbc.execute("set local lock_timeout = 0");
        jdbc.execute("set local statement_timeout = 0");
    }

    private void write(List<AuditEntry> entries) {
        limitWaiting();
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
                            + "ward_context, ward_check, reason, previous_hash, entry_hash, occurred_at) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    e.getSeq(), Timestamp.from(e.getTimestamp()), e.getActorId(), e.getActorRole(), e.getAction(), e.getResourceType(),
                    e.getResourceId(), e.getPatientId(), e.getWardContext(), e.getWardCheck().name(), e.getReason(), e.getPreviousHash(), e.getEntryHash(),
                    e.getOccurredAt() == null ? null : Timestamp.from(e.getOccurredAt()));
            last = e;
        }
        waitAsBefore();
    }

    private final class Pending implements TransactionSynchronization {
        private final List<AuditEntry> entries = new ArrayList<>();
        private boolean goesAhead;
        private String missed;

        @Override
        public void beforeCommit(boolean readOnly) {
            writeTheChange();
            if (goesAhead) missed = appendOrKeep(entries);
            else append(entries);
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
            if (missed != null && status != STATUS_ROLLED_BACK) log.error(missed);
            TransactionSynchronizationManager.unbindResourceIfPossible(AuditLog.this);
        }
    }
}
