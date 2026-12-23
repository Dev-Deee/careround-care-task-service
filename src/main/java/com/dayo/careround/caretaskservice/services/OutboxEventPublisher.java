package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import com.dayo.careround.caretaskservice.data.repositories.OutboxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxEventPublisher {

    private static final int BATCH_SIZE = 100;

    private static final long MAX_HOLD_SECONDS = 60;

    // A topic that fails while Kafka itself answers waits here, whole, so its events keep their order and take no place in
    // the batch. In memory: after a restart it is simply tried again.
    private record Hold(int failures, Instant until) {}

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaEventSender kafkaEventSender;
    private final OutboxRetryPolicy retryPolicy;
    private final OutboxCircuitBreaker circuitBreaker;
    private final Map<String, Hold> held = new HashMap<>(); // only the poll uses it, and polls never overlap

    @Scheduled(fixedDelay = 5000)
    public void processPendingEvents() {
        if (circuitBreaker.isOpen()) {
            log.warn("Circuit open — skipping outbox poll");
            return;
        }

        Instant now = Instant.now();
        Set<String> skip = new HashSet<>(Set.of("")); // never empty: "not in ()" is not valid SQL
        held.forEach((topic, hold) -> { if (hold.until().isAfter(now)) skip.add(topic); });
        List<OutboxEvent> pending = outboxEventRepository.findDue(OutboxStatus.PENDING, now, skip, PageRequest.of(0, BATCH_SIZE));

        for (OutboxEvent event : pending) {
            String topic = event.getEventType();
            if (skip.contains(topic)) continue;

            KafkaEventSender.Result result = send(event);
            boolean kafkaDown = false;
            if (result == KafkaEventSender.Result.UNAVAILABLE) {
                kafkaDown = !kafkaEventSender.pingHealthCheck();
                if (!kafkaDown) result = send(event); // Kafka may have come back just now: only a second failure blames the topic
            }

            switch (result) {
                case SENT -> {
                    retryPolicy.recordSuccess(event);
                    circuitBreaker.recordSuccess();
                    held.remove(topic);
                }
                case REJECTED -> retryPolicy.recordRejected(event); // the event is at fault, not Kafka
                case UNAVAILABLE -> {
                    retryPolicy.recordFailure(event); // stays due, so it is still the first of its topic
                    if (kafkaDown) {
                        circuitBreaker.recordFailure();
                    } else {
                        hold(topic);
                        skip.add(topic);
                    }
                }
            }
            outboxEventRepository.save(event);
            if (kafkaDown) return; // the rest would only wait for the same broker
        }
    }

    private KafkaEventSender.Result send(OutboxEvent event) {
        return kafkaEventSender.send(event.getEventType(), event.getIdempotencyKey(), event.getPayload());
    }

    private void hold(String topic) {
        int failures = held.containsKey(topic) ? held.get(topic).failures() + 1 : 1;
        long seconds = failures >= 4 ? MAX_HOLD_SECONDS : 5L << failures; // 10, 20, 40, then 60 s
        held.put(topic, new Hold(failures, Instant.now().plusSeconds(seconds)));
        log.error("Topic {} fails while Kafka answers: its events wait {} s, the others go on", topic, seconds);
    }

    @Scheduled(fixedDelay = 60000)
    public void checkCircuit() {
        circuitBreaker.attemptRecovery();
    }
}