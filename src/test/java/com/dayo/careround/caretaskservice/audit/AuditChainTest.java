package com.dayo.careround.caretaskservice.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Limit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

class AuditChainTest {

    private final List<AuditEntry> table = new ArrayList<>();
    private final TreeMap<Long, String> published = new TreeMap<>();
    private final AuditEntryRepository entries = mock(AuditEntryRepository.class);
    private final AuditCheckpoints checkpoints = mock(AuditCheckpoints.class);
    private final AuditVerifier verifier = new AuditVerifier(entries, checkpoints, mock(AuditMissedRepository.class));

    @BeforeEach
    void fiveEntries() {
        for (int i = 1; i <= 5; i++) table.add(next(i));
        when(checkpoints.all()).thenAnswer(x -> new TreeMap<>(published));
        when(entries.findBySeqGreaterThanOrderBySeq(anyLong(), any(Limit.class))).thenAnswer(x ->
                table.stream().filter(e -> e.getSeq() > (long) x.getArgument(0)).limit(x.<Limit>getArgument(1).max()).toList());
    }

    private AuditEntry next(long seq) {
        AuditEntry e = new AuditEntry();
        e.setSeq(seq);
        e.setTimestamp(Instant.parse("2026-01-01T10:00:00.123456Z").plusSeconds(seq));
        e.setActorId(UUID.randomUUID());
        e.setActorRole("NURSE");
        e.setAction("UPDATE");
        e.setResourceType("THING");
        e.setPatientId(UUID.randomUUID());
        e.setWardCheck(WardCheck.OUT_OF_WARD);
        e.setReason("covering tonight");
        e.setPreviousHash(table.isEmpty() ? null : table.getLast().getEntryHash());
        e.setEntryHash(AuditHash.of(e));
        return e;
    }

    @Test
    void anUntouchedChainIsIntact() {
        published.put(3L, table.get(2).getEntryHash());
        assertThat(verifier.verify()).isEqualTo(new AuditVerification(true, 5, 1, null, null, 0));
    }

    @Test
    void aChangeOfAnyColumnIsFoundAtItsEntry() {
        List<java.util.function.Consumer<AuditEntry>> changes = List.of(e -> e.setTimestamp(e.getTimestamp().plusNanos(1000)), e -> e.setActorId(UUID.randomUUID()),
                e -> e.setActorRole("DOCTOR"), e -> e.setAction("VIEW"), e -> e.setResourceType("OTHER"), e -> e.setResourceId(UUID.randomUUID()),
                e -> e.setPatientId(null), e -> e.setWardContext(UUID.randomUUID()), e -> e.setWardCheck(WardCheck.IN_WARD), e -> e.setReason(null));
        for (var change : changes) {
            table.clear();
            for (int i = 1; i <= 5; i++) table.add(next(i));
            change.accept(table.get(2));
            assertThat(verifier.verify().firstMismatchSeq()).isEqualTo(3L);
        }
    }

    @Test
    void anEntryTakenOutIsFound() {
        table.remove(2);
        assertThat(verifier.verify()).extracting(AuditVerification::intact, AuditVerification::firstMismatchSeq).containsExactly(false, 3L);
    }

    @Test
    void theNewestEntriesCutOffAreFoundOnlyByTheCheckpoint() {
        published.put(5L, table.get(4).getEntryHash());
        table.removeLast();
        assertThat(verifier.verify()).extracting(AuditVerification::intact, AuditVerification::firstMismatchSeq).containsExactly(false, 5L);
        published.clear();
        assertThat(verifier.verify().intact()).isTrue();
    }

    @Test
    void aChainRewrittenFromTheStartIsFoundByTheCheckpoint() {
        published.put(4L, table.get(3).getEntryHash());
        table.clear();
        for (int i = 1; i <= 5; i++) table.add(next(i));
        assertThat(verifier.verify()).extracting(AuditVerification::intact, AuditVerification::firstMismatchSeq).containsExactly(false, 4L);
    }

    @Test
    void withoutKafkaTheChainItselfIsStillChecked() {
        when(checkpoints.all()).thenThrow(new IllegalStateException("no broker"));
        assertThat(verifier.verify()).isEqualTo(new AuditVerification(true, 5, null, null, "not compared: no checkpoints could be read", 0));
        table.get(1).setReason("something else");
        assertThat(verifier.verify().firstMismatchSeq()).isEqualTo(2L);
    }

    @Test
    void textMovedToTheNextFieldChangesTheHash() {
        AuditEntry a = next(9), b = next(9);
        b.setActorId(a.getActorId());
        b.setPatientId(a.getPatientId());
        assertThat(AuditHash.of(a)).isEqualTo(AuditHash.of(b));
        a.setAction("AB"); a.setResourceType("C");
        b.setAction("A"); b.setResourceType("BC");
        assertThat(AuditHash.of(a)).isNotEqualTo(AuditHash.of(b));
    }

    @Test
    void theOriginalTimeOfALateEntryIsPartOfTheChain() {
        AuditEntry late = table.get(4); // the newest: nothing after it changes
        late.setOccurredAt(late.getTimestamp().minusSeconds(3600));
        assertThat(verifier.verify().firstMismatchSeq()).isEqualTo(5L); // marked as late afterwards
        late.setEntryHash(AuditHash.of(late));
        assertThat(verifier.verify().intact()).isTrue();
        late.setOccurredAt(late.getOccurredAt().plusSeconds(1));
        assertThat(verifier.verify().firstMismatchSeq()).isEqualTo(5L);
    }
}
