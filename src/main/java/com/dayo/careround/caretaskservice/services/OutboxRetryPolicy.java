package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Slf4j
@Component
public class OutboxRetryPolicy {

    public void recordSuccess(OutboxEvent event) {
        event.setStatus(OutboxStatus.SENT);
    }

    // Not confirmed: the event stays PENDING and due, however long that lasts, so an outage never strands one.
    public void recordFailure(OutboxEvent event) {
        event.setAttempts(event.getAttempts() + 1);
        event.setLastAttemptAt(Instant.now());
    }

    // Kafka refused the event itself (too large, not serialisable): retrying cannot help.
    public void recordRejected(OutboxEvent event) {
        event.setAttempts(event.getAttempts() + 1);
        event.setLastAttemptAt(Instant.now());
        event.setStatus(OutboxStatus.DEAD_LETTER);
        log.error("Outbox event {} ({}) moved to DEAD_LETTER: Kafka refused it", event.getId(), event.getEventType());
    }
}
