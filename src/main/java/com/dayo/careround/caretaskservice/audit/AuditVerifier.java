package com.dayo.careround.caretaskservice.audit;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Recomputes the whole chain and reports the first entry that is not what was written. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditVerifier {

    private static final int BATCH = 1000;

    private final AuditEntryRepository entries;
    private final AuditCheckpoints checkpoints;
    private final AuditMissedRepository missed;

    public AuditVerification verify() {
        TreeMap<Long, String> expected = null;
        try {
            expected = checkpoints.all(); // before the entries, so every checkpoint read is of an entry that must be there
        } catch (RuntimeException e) {
            log.warn("AUDIT the checkpoints could not be read, only the chain itself is checked: {}", e.getClass().getSimpleName());
        }
        Integer known = expected == null ? null : expected.size();
        long seq = 0;
        String previous = null;
        while (true) {
            List<AuditEntry> batch = entries.findBySeqGreaterThanOrderBySeq(seq, Limit.of(BATCH));
            for (AuditEntry e : batch) {
                if (e.getSeq() != seq + 1) return broken(seq, known, seq + 1, "the entry is missing");
                if (!Objects.equals(e.getPreviousHash(), previous)) return broken(seq, known, e.getSeq(), "it does not continue from the entry before it");
                if (!AuditHash.of(e).equals(e.getEntryHash())) return broken(seq, known, e.getSeq(), "its content was changed");
                String checkpoint = expected == null ? null : expected.remove(e.getSeq());
                if (checkpoint != null && !checkpoint.equals(e.getEntryHash())) return broken(seq, known, e.getSeq(), "it differs from the checkpoint: the chain was rewritten");
                seq = e.getSeq();
                previous = e.getEntryHash();
            }
            if (batch.size() < BATCH) break;
        }
        Map.Entry<Long, String> beyond = expected == null ? null : expected.higherEntry(seq);
        if (beyond != null) return broken(seq, known, seq + 1, "the newest entries are gone: a checkpoint names entry " + expected.lastKey());
        // Without checkpoints nobody can tell whether the newest entries are gone or all of it was written again.
        String unsure = seq > 0 && (known == null || known == 0) ? "not compared: no checkpoints could be read" : null;
        if (unsure != null) log.warn("AUDIT the chain is consistent, but it was {}", unsure);
        return new AuditVerification(true, seq, known, null, unsure, missed.countByAddedSeqIsNull());
    }

    private AuditVerification broken(long checked, Integer known, long seq, String problem) {
        log.error("AUDIT the chain is broken at entry {}: {}", seq, problem);
        return new AuditVerification(false, checked, known, seq, problem, missed.countByAddedSeqIsNull());
    }
}
