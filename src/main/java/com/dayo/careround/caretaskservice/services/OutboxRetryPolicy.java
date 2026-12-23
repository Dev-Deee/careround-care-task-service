package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Slf4j
@Component
public class OutboxRetryPolicy {

    private static final long MAX_BACKOFF_SECONDS = 60;

    public void recordSuccess(OutboxEvent event) {
        event.setStatus(OutboxStatus.SENT);
    }

    // Kafka could not be reached: kept PENDING however long that lasts, so an outage never strands an event.
    public void recordFailure(OutboxEvent event) {
        event.setAttempts(event.getAttempts() + 1);
        event.setLastAttemptAt(Instant.now());
        long backoffSeconds = event.getAttempts() >= 4 ? MAX_BACKOFF_SECONDS : (long) Math.pow(2, event.getAttempts()) * 5;
        event.setNextRetryAt(Instant.now().plusSeconds(backoffSeconds));
    }

    // Kafka refused the event itself (too large, not serialisable): retrying cannot help.
    public void recordRejected(OutboxEvent event) {
        event.setAttempts(event.getAttempts() + 1);
        event.setLastAttemptAt(Instant.now());
        event.setStatus(OutboxStatus.DEAD_LETTER);
        log.error("Outbox event {} ({}) moved to DEAD_LETTER: Kafka refused it", event.getId(), event.getEventType());
    }
}
