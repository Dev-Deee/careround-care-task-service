package com.dayo.careround.caretaskservice.services;

import com.dayo.careround.caretaskservice.data.models.OutboxEvent;
import com.dayo.careround.caretaskservice.data.models.enums.OutboxStatus;
import com.dayo.careround.caretaskservice.data.repositories.OutboxEventRepository;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** An outbox row is SENT only when the broker has confirmed it, and a Kafka outage never strands one. */
class OutboxDeliveryTest {

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
    private final OutboxEventRepository rows = mock(OutboxEventRepository.class);
    private final KafkaEventSender sender = new KafkaEventSender(kafka);
    private final OutboxEventPublisher publisher = new OutboxEventPublisher(rows, sender, new OutboxRetryPolicy(), new OutboxCircuitBreaker(sender));

    private OutboxEvent row(String key) {
        OutboxEvent e = new OutboxEvent();
        e.setEventType("T");
        e.setIdempotencyKey(key);
        e.setPayload("{}");
        e.setStatus(OutboxStatus.PENDING);
        e.setAttempts(0);
        e.setNextRetryAt(Instant.now());
        return e;
    }

    private void pending(OutboxEvent... events) {
        when(rows.findByStatusAndNextRetryAtLessThanEqual(eq(OutboxStatus.PENDING), any(), any())).thenReturn(new PageImpl<>(List.of(events)));
    }

    private static CompletableFuture<SendResult<String, String>> failed(Exception e) {
        return CompletableFuture.failedFuture(e);
    }

    @Test
    void aQueuedEventIsNotSentUntilTheBrokerConfirms() throws Exception {
        OutboxEvent e = row("a");
        pending(e);
        CompletableFuture<SendResult<String, String>> ack = new CompletableFuture<>();
        when(kafka.send("T", "a", "{}")).thenReturn(ack);

        Thread poll = new Thread(publisher::processPendingEvents);
        poll.start();
        verify(kafka, timeout(2000)).send("T", "a", "{}");
        poll.join(200);
        assertThat(poll.isAlive()).isTrue();
        assertThat(e.getStatus()).isEqualTo(OutboxStatus.PENDING);
        verify(rows, never()).save(any());

        ack.complete(null);
        poll.join(2000);
        assertThat(e.getStatus()).isEqualTo(OutboxStatus.SENT);
    }

    private void kafkaDown() {
        when(kafka.send(any(), any(), any())).thenAnswer(i -> failed(new TimeoutException("no broker")));
        when(kafka.send(any(), any())).thenAnswer(i -> failed(new TimeoutException("no broker")));
    }

    @Test
    void anOutageOfAnyLengthKeepsTheEventPendingAndFirstInLine() {
        OutboxEvent e = row("a");
        Instant due = e.getNextRetryAt();
        pending(e);
        kafkaDown();
        for (int i = 0; i < 9; i++) publisher.processPendingEvents(); // the circuit opens at 10

        assertThat(e.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(e.getAttempts()).isEqualTo(9);
        assertThat(e.getNextRetryAt()).isEqualTo(due);
    }

    @Test
    void theBatchStopsAtTheFirstUnreachableBrokerAndLosesNothing() {
        OutboxEvent a = row("a"), b = row("b");
        pending(a, b);
        kafkaDown();
        publisher.processPendingEvents();

        verify(kafka, times(1)).send(any(), any(), any());
        assertThat(List.of(a.getStatus(), b.getStatus())).containsOnly(OutboxStatus.PENDING);
        assertThat(b.getAttempts()).isZero();
    }

    @Test
    void oneTopicThatFailsHoldsUpOnlyItsOwnEvents() {
        OutboxEvent a = row("a"), b = row("b"), other = row("other");
        other.setEventType("OTHER");
        pending(a, b, other);
        when(kafka.send(eq("T"), any(), any())).thenAnswer(i -> failed(new TimeoutException("Topic T not present in metadata")));
        when(kafka.send("OTHER", "other", "{}")).thenReturn(CompletableFuture.completedFuture(null));
        when(kafka.send("health-check", "ping")).thenReturn(CompletableFuture.completedFuture(null));
        for (int i = 0; i < 20; i++) publisher.processPendingEvents();

        assertThat(other.getStatus()).isEqualTo(OutboxStatus.SENT);
        assertThat(b.getAttempts()).isZero(); // skipped, not tried one by one
        assertThat(a.getStatus()).isEqualTo(OutboxStatus.PENDING);
        assertThat(Duration.between(Instant.now(), a.getNextRetryAt())).isBetween(Duration.ofSeconds(50), Duration.ofSeconds(60));
    }

    @Test
    void eventsAreReadInTheOrderTheyWereWritten() {
        pending();
        publisher.processPendingEvents();
        verify(rows).findByStatusAndNextRetryAtLessThanEqual(any(), any(),
                argThat(p -> p.getSort().equals(org.springframework.data.domain.Sort.by("nextRetryAt", "createdAt"))));
    }

    @Test
    void anEventKafkaCanNeverAcceptIsDeadLetteredAndTheNextOneGoesOut() {
        OutboxEvent big = row("big"), next = row("next");
        pending(big, next);
        when(kafka.send("T", "big", "{}")).thenReturn(failed(new RecordTooLargeException("too large")));
        when(kafka.send("T", "next", "{}")).thenReturn(CompletableFuture.completedFuture(null));
        publisher.processPendingEvents();

        assertThat(big.getStatus()).isEqualTo(OutboxStatus.DEAD_LETTER);
        assertThat(next.getStatus()).isEqualTo(OutboxStatus.SENT);
    }
}
