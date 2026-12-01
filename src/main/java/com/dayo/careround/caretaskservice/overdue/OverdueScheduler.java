package com.dayo.careround.caretaskservice.overdue;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

// Queue updates from the task write paths. They run after the transaction commits (so the worker never sees a
// member before its row exists), off the request thread (a write never waits on Redis), and fail open: Redis down or
// a full backlog only logs WARN; reconciliation re-queues later.
// One thread, so updates for the same task keep their order (create then retract must not end up queued).
@Slf4j
@Component
public class OverdueScheduler {

    private final DeadlineQueue queue;
    private final ExecutorService executor;

    // The executor is deliberately not a bean: an Executor bean would make Spring Boot's own auto-configuration back off.
    @Autowired
    public OverdueScheduler(DeadlineQueue queue, @Value("${app.overdue.enqueue-backlog:1000}") int backlog) {
        this(queue, new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(backlog), r -> {
            Thread t = new Thread(r, "overdue-enqueue");
            t.setDaemon(true);
            return t;
        }));
    }

    OverdueScheduler(DeadlineQueue queue, ExecutorService executor) {
        this.queue = queue;
        this.executor = executor;
    }

    public void scheduleAfterCommit(UUID taskPublicId, Instant deadline) {
        afterCommit(() -> queue.schedule(taskPublicId, deadline), "queue", taskPublicId);
    }

    public void removeAfterCommit(UUID taskPublicId) {
        afterCommit(() -> queue.remove(taskPublicId), "dequeue", taskPublicId);
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow(); // anything left is rebuilt by the startup reconciliation
    }

    private void afterCommit(Runnable action, String what, UUID taskPublicId) {
        Runnable safe = () -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                warn(what, taskPublicId, e);
            }
        };
        Runnable submit = () -> {
            try {
                executor.execute(safe);
            } catch (RuntimeException e) { // backlog full, or shutting down
                warn(what, taskPublicId, e);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit.run();
                }
            });
        } else {
            submit.run();
        }
    }

    private static void warn(String what, UUID taskPublicId, RuntimeException e) {
        log.warn("Could not {} task {} on the overdue queue (reconciliation will fix it): {}", what, taskPublicId, e.getMessage());
    }
}
