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
            case DECLINED -> tx.executeWithoutResult(status ->
                    undoHold(checkout, "PAYMENT_PENDING", "PAYMENT_DECLINED", "payment declined"));
            case UNKNOWN -> checkouts.transition(checkout.id(), "PAYMENT_PENDING", "PAYMENT_UNKNOWN",
                    "payment timed out; the card may or may not have been charged");
            case SUCCEEDED -> {
                checkouts.transition(checkout.id(), "PAYMENT_PENDING", "PAID", null);
                allocateAndConfirm(checkout);
            }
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

    /** STEP 3: turn the held stock into a real order. Undo everything if it fails. */
    private void allocateAndConfirm(CheckoutRow checkout) {
        try {
            tx.executeWithoutResult(status -> {
                // Holds were placed at exact nodes at reserve time, so allocation = group by node.
                List<HeldLine> lines = reservations.findLines(checkout.reservationId());
                Map<String, List<HeldLine>> byNode = new TreeMap<>();
                for (HeldLine line : lines) {
                    inventory.commitSale(line.skuId(), line.nodeId(), line.qty());
                    byNode.computeIfAbsent(line.nodeId(), k -> new java.util.ArrayList<>()).add(line);
                }
                UUID orderId = orders.insertOrder(checkout.id());
                byNode.forEach((nodeId, nodeLines) -> {
                    UUID shipmentId = orders.insertShipment(orderId, nodeId);
                    nodeLines.forEach(l -> orders.insertShipmentLine(shipmentId, l.skuId(), l.qty()));
                });
                require(reservations.changeStatus(checkout.reservationId(), "CHECKING_OUT", "CONSUMED"));
                require(checkouts.transition(checkout.id(), "PAID", "CONFIRMED", null));
            });
        } catch (RuntimeException e) {
            // Undo in reverse order: give the money back, then give the stock back.
            log.error("Checkout {} failed after payment, compensating", checkout.id(), e);
            try {
                payments.refund(checkout.id().toString());
            } catch (RuntimeException refundError) {
                log.error("Refund for checkout {} failed; needs manual follow-up", checkout.id(), refundError);
            }
            tx.executeWithoutResult(status ->
                    undoHold(checkout, "PAID", "FAILED", "allocation failed; payment refunded"));
        }
    }

    /** Compensation: give held stock back and close the saga (inside a transaction). */
    private void undoHold(CheckoutRow checkout, String from, String to, String reason) {
        for (HeldLine line : reservations.findLines(checkout.reservationId())) {
            inventory.release(line.skuId(), line.nodeId(), line.qty());
        }
        require(reservations.changeStatus(checkout.reservationId(), "CHECKING_OUT", "RELEASED"));
        require(checkouts.transition(checkout.id(), from, to, reason));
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
