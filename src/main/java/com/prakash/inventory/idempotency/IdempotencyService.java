package com.prakash.inventory.idempotency;

import com.prakash.inventory.common.OutOfStockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Makes any write endpoint idempotent:
 *   same Idempotency-Key + same body  ->  same status code and same JSON, and the
 *   action runs only once, even across two replicas and even while the first
 *   call is still running.
 */
@Service
public class IdempotencyService {

    /** What we send back (and store): HTTP status + JSON body. */
    public record StoredResponse(int status, String body) {}

    private static final long WAIT_MILLIS = 10_000;   // how long a retry waits for the first call
    private static final long POLL_MILLIS = 100;      // how often it re-checks
    private static final int STALE_SECONDS = 30;      // IN_PROGRESS older than this = owner crashed

    private final IdempotencyRepository repo;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    public IdempotencyService(IdempotencyRepository repo,
                              PlatformTransactionManager txManager,
                              ObjectMapper json) {
        this.repo = repo;
        this.tx = new TransactionTemplate(txManager);
        this.json = json;
    }

    /**
     * @param key           value of the Idempotency-Key header
     * @param endpoint      e.g. "POST /reservations" (same key on another endpoint = misuse)
     * @param request       the request body, used to detect a key reused for a different request
     * @param action        the real work; runs at most once per key
     * @param successStatus status to return when the action succeeds (e.g. 201)
     */
    public StoredResponse execute(String key, String endpoint, Object request,
                                  Supplier<Object> action, int successStatus) {
        String hash = sha256(json.writeValueAsString(request));
        long deadline = System.currentTimeMillis() + WAIT_MILLIS;

        while (true) {
            // 1. Try to become the owner of this key.
            if (repo.tryClaim(key, endpoint, hash, STALE_SECONDS)) {
                return runAndRecord(key, action, successStatus);
            }

            // 2. Someone else owns it. Look at their row.
            IdempotencyRepository.Row row = repo.find(key).orElse(null);
            if (row == null) {
                continue; // the owner failed and removed the key: try to claim again
            }
            if (!row.endpoint().equals(endpoint) || !row.requestHash().equals(hash)) {
                throw new IdempotencyKeyReusedException(
                        "Idempotency-Key was already used for a different request");
            }
            if (row.status().equals("DONE")) {
                return new StoredResponse(row.responseCode(), row.responseBody()); // replay
            }

            // 3. Still IN_PROGRESS: wait a little and look again.
            if (System.currentTimeMillis() > deadline) {
                throw new RequestInProgressException(
                        "A request with this Idempotency-Key is still being processed; retry shortly");
            }
            sleep(POLL_MILLIS);
        }
    }

    /** We own the key: do the work and save the response in the SAME transaction. */
    private StoredResponse runAndRecord(String key, Supplier<Object> action, int successStatus) {
        try {
            return tx.execute(status -> {
                Object result = action.get();       // joins this transaction (@Transactional = REQUIRED)
                StoredResponse response = new StoredResponse(successStatus, json.writeValueAsString(result));
                if (!repo.markDone(key, response.status(), response.body())) {
                    // Another execution already completed this key: undo our work.
                    throw new IllegalStateException("Idempotency key already completed elsewhere");
                }
                return response;                    // commit: work + DONE together, or neither
            });
        } catch (OutOfStockException e) {
            // A business "no" is a real answer: store it, so a replay gets the same 409.
            StoredResponse response = new StoredResponse(409, json.writeValueAsString(
                    Map.of("error", "OUT_OF_STOCK", "message", e.getMessage())));
            repo.markDone(key, response.status(), response.body());
            return response;
        } catch (RuntimeException e) {
            // Unexpected failure (bug, DB down): nothing was committed, so free the key
            // and let the client retry with it.
            repo.deleteInProgress(key);
            throw e;
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every JVM ships SHA-256
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RequestInProgressException("Interrupted while waiting");
        }
    }
}
