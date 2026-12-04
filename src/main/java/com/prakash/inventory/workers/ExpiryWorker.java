package com.prakash.inventory.workers;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs on EVERY replica, every few seconds, with nobody calling an API.
 * Both replicas can run it at the same time safely: SKIP LOCKED makes them
 * take different holds. If one replica dies, the other keeps expiring.
 */
@Component
public class ExpiryWorker {

    private static final int BATCH_SIZE = 100;
    private static final int MAX_BATCHES_PER_RUN = 50; // don't hog the thread forever

    private final ExpiryService expiry;

    public ExpiryWorker(ExpiryService expiry) {
        this.expiry = expiry;
    }

    // fixedDelay: wait poll-ms AFTER the previous run finishes, so runs never overlap.
    @Scheduled(fixedDelayString = "${app.expiry.poll-ms:2000}")
    public void run() {
        for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
            if (expiry.expireBatch(BATCH_SIZE) == 0) {
                return; // nothing more is overdue
            }
        }
    }
}
