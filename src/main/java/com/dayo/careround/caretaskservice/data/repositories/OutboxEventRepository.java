package com.dayo.careround.caretaskservice.data.repositories;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, UUID> {
    // In the order they were written, leaving out topics on hold (never pass an empty collection).
    @Query("select e from OutboxEvent e where e.status = :status and e.nextRetryAt <= :now and e.eventType not in :held "
            + "order by e.nextRetryAt, e.createdAt")
    List<OutboxEvent> findDue(@Param("status") OutboxStatus status, @Param("now") Instant now,
                              @Param("held") Collection<String> held, Pageable pageable);
    boolean existsByIdempotencyKey(String idempotencyKey);
    List<OutboxEvent>findByStatus(OutboxStatus status);
}