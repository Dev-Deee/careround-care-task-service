package com.dayo.careround.caretaskservice.services;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SerializationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class KafkaEventSender {

    // REJECTED: this record can never be accepted. UNAVAILABLE: anything else, so the broker may take it later.
    public enum Result { SENT, UNAVAILABLE, REJECTED }

    // Longer than the producer's own delivery.timeout.ms (application.properties), so the producer has always given its
    // final answer by then and an unconfirmed event is not still on its way when it is sent again.
    private static final long SEND_TIMEOUT_SECONDS = 15;

    private final KafkaTemplate<String, String> kafkaTemplate;

    // Waits for the broker's ack, so a row is marked SENT only once the event is on Kafka.
    public Result send(String topic, String key, String payload) {
        try {
            kafkaTemplate.send(topic, key, payload).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return Result.SENT;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            log.error("Failed to publish event to topic {}: {}", topic, e.getMessage());
            return isPermanent(e) ? Result.REJECTED : Result.UNAVAILABLE;
        }
    }

    private static boolean isPermanent(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RecordTooLargeException || t instanceof SerializationException || t instanceof InvalidTopicException) return true;
        }
        return false;
    }

    public boolean pingHealthCheck() {
        try {
            kafkaTemplate.send("health-check", "ping").get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }
}
