package com.prakash.inventory.workers;

import com.prakash.inventory.checkout.SagaRecoveryService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs on EVERY replica, every few seconds. Safe because claimDue() uses
 * FOR UPDATE SKIP LOCKED + a lease: two replicas never work on the same checkout.
 * This is also what makes us survive kill -9: whatever a dead replica left behind,
 * the surviving one finds and finishes.
 */
@Component
public class SagaRecoveryWorker {

    private static final int BATCH = 20;
    private static final int MAX_BATCHES_PER_RUN = 10;

    private final SagaRecoveryService recovery;

    public SagaRecoveryWorker(SagaRecoveryService recovery) {
        this.recovery = recovery;
    }

    @Scheduled(fixedDelayString = "${app.recovery.poll-ms:2000}")
    public void run() {
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            if (recovery.recoverBatch(BATCH) < BATCH) {
                return; // nothing more due right now
            }
        }
    }
}
