package com.prakash.inventory.idempotency;

import com.prakash.inventory.common.ApiException;
import com.prakash.inventory.common.ApiExceptionHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Supplier;

/**
 * Makes any write endpoint idempotent:
 *   same Idempotency-Key + same body  ->  same status code and same JSON, and the
 *   action runs only once, even across two replicas and even while the first
 *   call is still running.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    /** What the action produced: HTTP status + body (any object, turned into JSON). */
    public record ActionResult(int status, Object body) {}

    /** What we send back (and store): HTTP status + JSON text. */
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
     * @param inTransaction true  = run the action and save the response in ONE database
     *                              transaction (reservations: all-or-nothing, strongest guarantee)
     *                      false = the action manages its own transactions (checkout: it calls
     *                              the payment provider, and we must never hold a DB transaction
     *                              open during a slow network call). The action must then be
     *                              safe to repeat by itself; checkout is, via reservation_id UNIQUE.
     */
    public StoredResponse execute(String key, String endpoint, Object request,
                                  Supplier<ActionResult> action, boolean inTransaction) {
        String hash = sha256(json.writeValueAsString(request));
        long deadline = System.currentTimeMillis() + WAIT_MILLIS;

        while (true) {
            // 1. Try to become the owner of this key.
            if (repo.tryClaim(key, endpoint, hash, STALE_SECONDS)) {
                return inTransaction
                        ? runInTransaction(key, action)
                        : runWithoutTransaction(key, action);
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

    /** Work + saved response commit together, or neither does. */
    private StoredResponse runInTransaction(String key, Supplier<ActionResult> action) {
        try {
            return tx.execute(status -> {
                StoredResponse response = toStored(action.get()); // joins this transaction
                if (!repo.markDone(key, response.status(), response.body())) {
                    // Another execution already completed this key: undo our work.
                    throw new IllegalStateException("Idempotency key already completed elsewhere");
                }
                return response;
            });
        } catch (ApiException e) {
            return storeBusinessError(key, e);
        } catch (RuntimeException e) {
            repo.deleteInProgress(key); // nothing was committed: let the client retry
            throw e;
        }
    }

    /** The action commits its own steps; we record the final answer afterwards. */
    private StoredResponse runWithoutTransaction(String key, Supplier<ActionResult> action) {
        try {
            StoredResponse response = toStored(action.get());
            if (!repo.markDone(key, response.status(), response.body())) {
                log.warn("Idempotency key {} was already completed by another execution", key);
            }
            return response;
        } catch (ApiException e) {
            return storeBusinessError(key, e);
        } catch (RuntimeException e) {
            repo.deleteInProgress(key);
            throw e;
        }
    }

    /** A business "no" (409 OUT_OF_STOCK, ...) is a real answer: store it so a replay gets it too. */
    private StoredResponse storeBusinessError(String key, ApiException e) {
        StoredResponse response = new StoredResponse(e.status(),
                json.writeValueAsString(ApiExceptionHandler.body(e.code(), e.getMessage())));
        repo.markDone(key, response.status(), response.body());
        return response;
    }

    private StoredResponse toStored(ActionResult result) {
        return new StoredResponse(result.status(), json.writeValueAsString(result.body()));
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
