package com.dayo.careround.caretaskservice.audit;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Optional;

/** Reading only. Entries are added by AuditLog; nothing changes or deletes them. */
public interface AuditEntryRepository extends Repository<AuditEntry, Long>, JpaSpecificationExecutor<AuditEntry> {

    Optional<AuditEntry> findTopByOrderBySeqDesc();

    List<AuditEntry> findBySeqGreaterThanOrderBySeq(long seq, Limit limit);
}
