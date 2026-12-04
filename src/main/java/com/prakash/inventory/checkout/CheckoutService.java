package com.prakash.inventory.checkout;

import com.prakash.inventory.api.CheckoutResponse;
import com.prakash.inventory.checkout.CheckoutRepository.CheckoutRow;
import com.prakash.inventory.common.ApiException;
import com.prakash.inventory.idempotency.IdempotencyService.ActionResult;
import com.prakash.inventory.payment.PaymentClient;
import com.prakash.inventory.payment.PaymentClient.ChargeResult;
import com.prakash.inventory.reservation.InventoryRepository;
import com.prakash.inventory.reservation.ReservationRepository;
import com.prakash.inventory.reservation.ReservationRepository.HeldLine;
import com.prakash.inventory.reservation.ReservationRepository.HoldState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The checkout SAGA:
 *
 *   1. confirm reservation  (DB tx: hold ACTIVE -> CHECKING_OUT, checkout row PAYMENT_PENDING)
 *   2. charge payment       (network call, NO transaction open)
 *   3. allocate + confirm   (DB tx: stock sold, order + shipments, CONFIRMED)
 *
 * Each step commits on its own, and the state is saved BEFORE each risky step.
 * If a step fails, we undo exactly what the earlier steps did (compensation):
 *   - payment declined          -> release the hold                 -> PAYMENT_DECLINED
 *   - payment unknown (timeout) -> keep the hold, decide later      -> PAYMENT_UNKNOWN
 *   - step 3 fails after paying -> refund, then release the hold    -> FAILED
 *
 * Checkouts left half-way (PAYMENT_UNKNOWN, or a crash) are finished later by
 * SagaRecoveryService, which re-uses the steps below.
 */
@Service
public class CheckoutService {

    private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

    private final ReservationRepository reservations;
    private final InventoryRepository inventory;
    private final CheckoutRepository checkouts;
    private final OrderRepository orders;
    private final PaymentClient payments;
    private final TransactionTemplate tx;

    public CheckoutService(ReservationRepository reservations, InventoryRepository inventory,
                           CheckoutRepository checkouts, OrderRepository orders,
                           PaymentClient payments, PlatformTransactionManager txManager) {
        this.reservations = reservations;
        this.inventory = inventory;
        this.checkouts = checkouts;
        this.orders = orders;
        this.payments = payments;
        this.tx = new TransactionTemplate(txManager);
    }

    public ActionResult checkout(UUID reservationId) {
        // Already checked out (retry with a new key, or a duplicate)? Report it, don't redo it.
        Optional<CheckoutRow> existing = checkouts.findByReservation(reservationId);
        if (existing.isPresent()) {
            return toResult(existing.get());
        }

        // STEP 1: confirm the reservation and persist the saga BEFORE touching money.
        CheckoutRow checkout = tx.execute(status -> confirmReservation(reservationId));

        // STEP 2: charge. No DB transaction is open while we wait on the network.
        ChargeResult charge = payments.charge(checkout.id().toString(), checkout.amountCents());
        log.info("Checkout {} payment result: {}", checkout.id(), charge);

        switch (charge) {
            case DECLINED -> release(checkout, "PAYMENT_PENDING", "PAYMENT_DECLINED", "payment declined");
            case UNKNOWN -> checkouts.transition(checkout.id(), "PAYMENT_PENDING", "PAYMENT_UNKNOWN",
                    "payment timed out; the card may or may not have been charged");
            case SUCCEEDED -> markPaidAndConfirm(checkout, "PAYMENT_PENDING");
        }
        return toResult(checkouts.findById(checkout.id()).orElseThrow());
    }

    /** GET /checkout/{id}: current state of a checkout. */
    public Optional<CheckoutResponse> find(UUID checkoutId) {
        return checkouts.findById(checkoutId).map(this::toResponse);
    }

    // ---------------------------------------------------------------- steps

    /** STEP 1 (inside a transaction). */
    private CheckoutRow confirmReservation(UUID reservationId) {
        HoldState hold = reservations.lockForCheckout(reservationId)
                .orElseThrow(() -> new ApiException(404, "RESERVATION_NOT_FOUND", "No reservation " + reservationId));
        if (!hold.status().equals("ACTIVE")) {
            throw new ApiException(409, "RESERVATION_NOT_ACTIVE", "Reservation is " + hold.status());
        }
        if (!hold.live()) {
            throw new ApiException(409, "RESERVATION_EXPIRED", "Reservation hold has expired");
        }
        // CHECKING_OUT holds are never touched by the expiry worker: payment can't lose its stock.
        reservations.changeStatus(reservationId, "ACTIVE", "CHECKING_OUT");
        return checkouts.insertPending(reservationId, reservations.amountCents(reservationId));
    }

    /*
     * The steps below are used by BOTH the live request and the recovery worker
     * (SagaRecoveryService), so each one must be safe to run twice or at the same time.
     * The rule: do the guarded state change FIRST ("UPDATE ... WHERE status = <expected>").
     * That UPDATE locks the checkout row; whoever comes second waits, then sees the status
     * has moved on, changes 0 rows, and does nothing. So stock is never sold or released twice.
     */

    /** The money is taken: record PAID, then do step 3. */
    void markPaidAndConfirm(CheckoutRow checkout, String from) {
        if (checkouts.transition(checkout.id(), from, "PAID", null)) {
            confirmPaid(checkout);
            return;
        }
        // Someone else already decided this checkout while we were waiting for the payment.
        // If they gave up on it (released the stock), the customer must not pay for nothing.
        String now = checkouts.findById(checkout.id()).map(CheckoutRow::status).orElse("");
        if (now.equals("FAILED") || now.equals("PAYMENT_DECLINED")) {
            log.warn("Checkout {} was charged after it had been closed as {}: refunding", checkout.id(), now);
            refundQuietly(checkout);
        }
    }

    /** STEP 3: turn the held stock into a real order. Undo everything if it fails. */
    void confirmPaid(CheckoutRow checkout) {
        try {
            tx.executeWithoutResult(status -> {
                // Guard first (see above). If it is not PAID any more, someone else finished it.
                if (!checkouts.transition(checkout.id(), "PAID", "CONFIRMED", null)) {
                    return;
                }
                // Holds were placed at exact nodes at reserve time, so allocation = group by node.
                List<HeldLine> lines = reservations.findLines(checkout.reservationId());
                Map<String, List<HeldLine>> byNode = new TreeMap<>();
                for (HeldLine line : lines) {
                    inventory.commitSale(line.skuId(), line.nodeId(), line.bucket(), line.qty());
                    byNode.computeIfAbsent(line.nodeId(), k -> new ArrayList<>()).add(line);
                }
                UUID orderId = orders.insertOrder(checkout.id());
                byNode.forEach((nodeId, nodeLines) -> {
                    UUID shipmentId = orders.insertShipment(orderId, nodeId);
                    nodeLines.forEach(l -> orders.insertShipmentLine(shipmentId, l.skuId(), l.qty()));
                });
                require(reservations.changeStatus(checkout.reservationId(), "CHECKING_OUT", "CONSUMED"));
            });
        } catch (RuntimeException e) {
            // The transaction rolled back, so the checkout is still PAID and the stock still held.
            // Undo in reverse order: give the money back, then give the stock back.
            log.error("Checkout {} failed after payment, compensating", checkout.id(), e);
            refundQuietly(checkout);
            release(checkout, "PAID", "FAILED", "allocation failed; payment refunded");
        }
    }

    /**
     * Compensation: give the held stock back and close the saga, in one transaction.
     * Returns false (and changes nothing) if the checkout is no longer in `from`.
     */
    boolean release(CheckoutRow checkout, String from, String to, String reason) {
        Boolean done = tx.execute(status -> {
            if (!checkouts.transition(checkout.id(), from, to, reason)) {
                return false;
            }
            for (HeldLine line : reservations.findLines(checkout.reservationId())) {
                inventory.release(line.skuId(), line.nodeId(), line.bucket(), line.qty());
            }
            require(reservations.changeStatus(checkout.reservationId(), "CHECKING_OUT", "RELEASED"));
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    private void refundQuietly(CheckoutRow checkout) {
        try {
            payments.refund(checkout.id().toString());
        } catch (RuntimeException refundError) {
            log.error("Refund for checkout {} failed; needs manual follow-up", checkout.id(), refundError);
        }
    }

    private static void require(boolean ok) {
        if (!ok) {
            // Someone else already moved this saga on: roll back our transaction.
            throw new IllegalStateException("Saga state changed concurrently");
        }
    }

    // ---------------------------------------------------------------- responses

    private ActionResult toResult(CheckoutRow row) {
        int httpStatus = switch (row.status()) {
            case "CONFIRMED" -> 201;
            case "PAYMENT_DECLINED" -> 402;
            case "FAILED" -> 409;
            default -> 202; // PAYMENT_PENDING, PAID, PAYMENT_UNKNOWN: accepted, still being resolved
        };
        return new ActionResult(httpStatus, toResponse(row));
    }

    private CheckoutResponse toResponse(CheckoutRow row) {
        UUID orderId = orders.findOrderId(row.id()).orElse(null);
        return new CheckoutResponse(row.id(), row.reservationId(), row.status(), row.amountCents(),
                orderId, orderId == null ? List.of() : orders.findShipments(orderId),
                row.failureReason());
    }
}
