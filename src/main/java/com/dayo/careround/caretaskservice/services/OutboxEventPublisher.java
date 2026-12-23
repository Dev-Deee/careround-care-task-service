package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import com.dayo.careround.caretaskservice.data.repositories.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventPublisher {

    private static final int BATCH_SIZE = 100;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaEventSender kafkaEventSender;
    private final OutboxRetryPolicy retryPolicy;
    private final OutboxCircuitBreaker circuitBreaker;

    @Scheduled(fixedDelay = 5000)
    public void processPendingEvents() {
        if (circuitBreaker.isOpen()) {
            log.warn("Circuit open — skipping outbox poll");
            return;
        }

        Page<OutboxEvent> pending = outboxEventRepository
                .findByStatusAndNextRetryAtLessThanEqual(
                        OutboxStatus.PENDING,
                        Instant.now(),
                        PageRequest.of(0, BATCH_SIZE, Sort.by("nextRetryAt", "createdAt"))
                );

        Set<String> failedTopics = new HashSet<>();
        for (OutboxEvent event : pending) {
            if (failedTopics.contains(event.getEventType())) continue;
            KafkaEventSender.Result result = kafkaEventSender.send(event.getEventType(), event.getIdempotencyKey(), event.getPayload());

            if (result == KafkaEventSender.Result.SENT) {
                retryPolicy.recordSuccess(event);
                circuitBreaker.recordSuccess();
            } else if (result == KafkaEventSender.Result.REJECTED) {
                retryPolicy.recordRejected(event); // the broker answered: the event is at fault, not Kafka
            } else if (kafkaEventSender.pingHealthCheck()) {
                // Kafka answers, only this topic does not: its events wait, the others go on.
                retryPolicy.recordFailure(event);
                failedTopics.add(event.getEventType());
            } else {
                // Kafka is down: the event stays first in line, so events still go out in the order they were written.
                retryPolicy.recordOutage(event);
                circuitBreaker.recordFailure();
                outboxEventRepository.save(event);
                return; // the rest would only wait for the same broker
            }

            outboxEventRepository.save(event);
        }
    }

    @Scheduled(fixedDelay = 60000)
    public void checkCircuit() {
        circuitBreaker.attemptRecovery();
    }
}