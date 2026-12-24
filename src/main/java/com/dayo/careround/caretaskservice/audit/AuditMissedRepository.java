package com.dayo.careround.caretaskservice.audit;

import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.UUID;

public interface AuditMissedRepository extends Repository<AuditMissedEntry, UUID> {

    long countByAddedSeqIsNull();

    List<AuditMissedEntry> findByAddedSeqIsNullOrderByOccurredAtAscPositionAsc(Limit limit);

    // The ones still waiting first.
    @Query("select m from AuditMissedEntry m order by case when m.addedSeq is null then 0 else 1 end, m.occurredAt desc, m.id")
    Page<AuditMissedEntry> all(Pageable page);
}
