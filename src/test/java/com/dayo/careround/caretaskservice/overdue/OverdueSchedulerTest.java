package com.dayo.careround.caretaskservice.overdue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

// The write path must never wait on Redis. Latches, no sleeps: a blocked queue stands in for Redis being down.
@Timeout(10)
class OverdueSchedulerTest {

    private static final Instant DEADLINE = Instant.parse("2026-01-01T00:00:00Z");
    private final UUID task = UUID.randomUUID();
    private OverdueScheduler scheduler;

    @AfterEach
    void stop() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
        if (scheduler != null) scheduler.shutdown();
    }

    // Blocks schedule() until released, records what ran.
    private static class BlockingQueueStub implements DeadlineQueue {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), removed = new CountDownLatch(1);
        final List<String> calls = new CopyOnWriteArrayList<>();

        public void schedule(UUID id, Instant at) {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted");
            }
            calls.add("schedule");
        }
        public void remove(UUID id) { calls.add("remove"); removed.countDown(); }
        public List<UUID> due(Instant now, int limit) { return List.of(); }
        public boolean claim(UUID id) { return false; }
    }

    @Test
    void callerReturnsWhileRedisIsStuckAndOrderIsKept() throws Exception {
        BlockingQueueStub q = new BlockingQueueStub();
        scheduler = new OverdueScheduler(q, 10);
        scheduler.scheduleAfterCommit(task, DEADLINE); // returns although schedule() is blocked
        q.entered.await();
        scheduler.removeAfterCommit(task);
        assertTrue(q.calls.isEmpty());
        q.release.countDown();
        q.removed.await();
        assertEquals(List.of("schedule", "remove"), q.calls);
    }

    @Test
    void fullBacklogIsDroppedWithoutFailingTheCaller() throws Exception {
        BlockingQueueStub q = new BlockingQueueStub();
        scheduler = new OverdueScheduler(q, 1);
        scheduler.scheduleAfterCommit(task, DEADLINE);
        q.entered.await();                              // worker busy
        scheduler.scheduleAfterCommit(task, DEADLINE);  // fills the backlog
        assertDoesNotThrow(() -> scheduler.scheduleAfterCommit(task, DEADLINE)); // dropped
        q.release.countDown();
    }

    @Test
    void redisErrorDoesNotKillTheWorkerThread() throws Exception {
        CountDownLatch removed = new CountDownLatch(1);
        scheduler = new OverdueScheduler(new DeadlineQueue() {
            public void schedule(UUID id, Instant at) { throw new IllegalStateException("redis down"); }
            public void remove(UUID id) { removed.countDown(); }
            public List<UUID> due(Instant now, int limit) { return List.of(); }
            public boolean claim(UUID id) { return false; }
        }, 10);
        assertDoesNotThrow(() -> scheduler.scheduleAfterCommit(task, DEADLINE));
        scheduler.removeAfterCommit(task);
        removed.await();
    }

    @Test
    void nothingIsQueuedBeforeCommit() throws Exception {
        BlockingQueueStub q = new BlockingQueueStub();
        scheduler = new OverdueScheduler(q, 10);
        TransactionSynchronizationManager.initSynchronization();
        scheduler.scheduleAfterCommit(task, DEADLINE);
        assertEquals(1, q.entered.getCount());
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        q.entered.await();
        q.release.countDown();
    }
}
