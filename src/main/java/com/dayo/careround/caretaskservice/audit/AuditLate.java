package com.dayo.careround.caretaskservice.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

/** Adds the entries an emergency or work of the system had to go without, once the log can be written again: marked as late, with their own time. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditLate {

    private static final int BATCH = 100;

    private final AuditMissedRepository missed;
    private final AuditLog auditLog;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactionTemplate;

    public void addMissed() {
        long waiting = missed.countByAddedSeqIsNull();
        if (waiting == 0) return;
        try {
            Integer added = transactionTemplate.execute(tx -> addBatch());
            log.warn("AUDIT {} missed entries added late, {} still wait", added, waiting - added);
        } catch (RuntimeException e) {
            log.error("AUDIT {} entries still wait to be added: {}", waiting, AuditLog.cause(e));
        }
    }

    private int addBatch() {
        // One instance at a time; the other finds them added.
        jdbc.query("select pg_advisory_xact_lock(?)", rs -> { }, AuditLog.LOCK + 1);
        List<AuditMissedEntry> rows = missed.findByAddedSeqIsNullOrderByOccurredAtAscPositionAsc(Limit.of(BATCH));
        List<AuditEntry> entries = new ArrayList<>();
        for (AuditMissedEntry m : rows) {
            AuditEntry e = new AuditEntry();
            e.setOccurredAt(m.getOccurredAt());
            e.setActorId(m.getActorId());
            e.setActorRole(m.getActorRole());
            e.setAction(m.getAction());
            e.setResourceType(m.getResourceType());
            e.setResourceId(m.getResourceId());
            e.setPatientId(m.getPatientId());
            e.setWardContext(m.getWardContext());
            e.setWardCheck(m.getWardCheck());
            e.setReason(m.getReason());
            entries.add(e);
        }
        if (entries.isEmpty()) return 0;
        auditLog.append(entries);
        auditLog.limitWaiting(); // still holding the lock of the log
        for (int i = 0; i < rows.size(); i++) { // in the same transaction: added exactly once
            jdbc.update("update audit_missed_entries set added_at = ?, added_seq = ? where id = ?",
                    Timestamp.from(entries.get(i).getTimestamp()), entries.get(i).getSeq(), rows.get(i).getId());
        }
        return entries.size();
    }
}
