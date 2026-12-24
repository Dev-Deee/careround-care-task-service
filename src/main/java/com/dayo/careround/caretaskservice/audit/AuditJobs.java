package com.dayo.careround.caretaskservice.audit;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** On a thread of its own: neither a long check nor a slow Kafka may hold up the timers, which carry emergencies. */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditJobs {

    private final AuditCheckpoints checkpoints;
    private final AuditVerifier verifier;
    private final AuditLate late;
    private final ExecutorService thread = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("audit").daemon().factory());

    @Scheduled(fixedDelayString = "${app.audit.checkpoint-every:5m}", initialDelayString = "${app.audit.checkpoint-every:5m}")
    public void checkpoint() {
        run("checkpoint", checkpoints::publish);
    }

    @Scheduled(fixedDelayString = "${app.audit.late-every:30s}", initialDelayString = "${app.audit.late-every:30s}")
    public void addMissed() {
        run("late entries", late::addMissed);
    }

    @Scheduled(cron = "${app.audit.verify-cron:0 30 2 * * *}")
    public void verify() {
        run("verification", () -> {
            AuditVerification result = verifier.verify();
            if (result.intact() && result.problem() == null) log.info("AUDIT the chain is intact: {} entries, {} checkpoints", result.entriesChecked(), result.checkpointsChecked());
        });
    }

    private void run(String what, Runnable job) {
        thread.execute(() -> {
            try {
                job.run();
            } catch (RuntimeException e) {
                log.error("AUDIT {} failed: {}", what, e.toString());
            }
        });
    }

    @PreDestroy
    void stop() {
        thread.shutdown();
    }
}
