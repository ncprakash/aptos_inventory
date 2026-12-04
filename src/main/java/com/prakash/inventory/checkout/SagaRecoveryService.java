package com.prakash.inventory.checkout;

import com.prakash.inventory.checkout.CheckoutRepository.CheckoutRow;
import com.prakash.inventory.payment.PaymentClient;
import com.prakash.inventory.payment.PaymentClient.ProviderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Finishes (or undoes) checkouts that were left half-way:
 *
 *   PAYMENT_UNKNOWN  the payment timed out              -> ask the provider what really happened
 *   PAYMENT_PENDING  we crashed during the payment call  -> ask the provider what really happened
 *   PAID             we crashed before creating the order -> just do step 3 again
 *
 * Provider answers:
 *   CHARGED      -> PAID -> CONFIRMED (order + shipments)
 *   DECLINED     -> release stock, PAYMENT_DECLINED
 *   NOT_CHARGED  -> release stock, FAILED   (the money never moved, so giving up is safe)
 *   REFUNDED     -> release stock, FAILED
 *   UNREACHABLE  -> do nothing now; the lease from claimDue() makes us retry later (backoff)
 *
 * We never GUESS: an unknown payment keeps its stock until the provider gives a real answer.
 */
@Service
public class SagaRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(SagaRecoveryService.class);

    private final CheckoutRepository checkouts;
    private final CheckoutService saga;
    private final PaymentClient payments;

    public SagaRecoveryService(CheckoutRepository checkouts, CheckoutService saga, PaymentClient payments) {
        this.checkouts = checkouts;
        this.saga = saga;
        this.payments = payments;
    }

    /** Claims up to `limit` due checkouts and tries to resolve each one. Returns how many it claimed. */
    public int recoverBatch(int limit) {
        List<CheckoutRow> due = checkouts.claimDue(limit);
        for (CheckoutRow checkout : due) {
            try {
                recover(checkout);
            } catch (RuntimeException e) {
                // One bad checkout must not stop the others. Its lease expires and it is retried later.
                log.error("Recovery of checkout {} failed; will retry", checkout.id(), e);
            }
        }
        return due.size();
    }

    void recover(CheckoutRow checkout) {
        String from = checkout.status();
        if (from.equals("PAID")) {
            log.info("Recovery: checkout {} was paid but has no order yet, finishing it", checkout.id());
            saga.confirmPaid(checkout);
            return;
        }

        // PAYMENT_PENDING or PAYMENT_UNKNOWN: only the provider knows the truth.
        ProviderStatus truth = payments.lookup(checkout.id().toString());
        log.info("Recovery: checkout {} ({}) provider says {}", checkout.id(), from, truth);
        switch (truth) {
            case CHARGED -> saga.markPaidAndConfirm(checkout, from);
            case DECLINED -> saga.release(checkout, from, "PAYMENT_DECLINED",
                    "payment declined (found by reconciliation)");
            case NOT_CHARGED -> saga.release(checkout, from, "FAILED",
                    "payment was never charged; hold released");
            case REFUNDED -> saga.release(checkout, from, "FAILED",
                    "payment was refunded; hold released");
            case UNREACHABLE -> {
                // keep the hold, try again after the backoff
            }
        }
    }
}
