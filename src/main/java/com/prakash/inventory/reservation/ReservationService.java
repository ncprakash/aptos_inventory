package com.prakash.inventory.reservation;

import com.prakash.inventory.allocation.AllocationExplainer;
import com.prakash.inventory.allocation.Allocator;
import com.prakash.inventory.allocation.GreedyAllocator;
import com.prakash.inventory.allocation.NodeStock;
import com.prakash.inventory.allocation.PlannedLine;
import com.prakash.inventory.api.ReserveRequest;
import com.prakash.inventory.api.ReserveResponse;
import com.prakash.inventory.common.OutOfStockException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.TreeMap;

/**
 * POST /reservations business logic. One call = one database transaction:
 * either the whole cart is held, or nothing is.
 */
@Service
public class ReservationService {

    private final InventoryRepository inventory;
    private final ReservationRepository reservations;
    private final Allocator allocator;
    private final int holdSeconds;
    private final ObjectMapper json;
    private final GreedyAllocator greedy = new GreedyAllocator();

    public ReservationService(InventoryRepository inventory,
                              ReservationRepository reservations,
                              Allocator allocator,
                              @Value("${app.reservation.hold-seconds:300}") int holdSeconds,
                              ObjectMapper json) {
        this.inventory = inventory;
        this.reservations = reservations;
        this.allocator = allocator;
        this.holdSeconds = holdSeconds;
        this.json = json;
    }

    @Transactional
    public ReserveResponse reserve(ReserveRequest request) {
        // 1. Merge duplicate lines: [SHOE x1, SHOE x2] -> {SHOE: 3}.
        Map<String, Integer> demand = new TreeMap<>();
        for (ReserveRequest.Line line : request.lines()) {
            demand.merge(line.skuId(), line.qty(), Integer::sum);
        }

        // 2. Read a stock snapshot and plan where each item comes from.
        List<NodeStock> stock = inventory.findSellableStock(demand.keySet());
        List<PlannedLine> plan = allocator
                .plan(request.shipLat(), request.shipLon(), demand, stock)
                .orElseThrow(() -> new OutOfStockException("Not enough stock for this cart"));

        // 3. Sort by (sku, node) so every request locks rows in the SAME order.
        //    Two carts locking rows in opposite orders could deadlock.
        List<PlannedLine> ordered = plan.stream()
                .sorted(Comparator.comparing(PlannedLine::skuId)
                        .thenComparing(PlannedLine::nodeId))
                .toList();

        // 4. Reserve each line with the conditional UPDATE (in one of its buckets).
        //    If any line fails, throwing rolls back the lines already reserved.
        int[] buckets = new int[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            PlannedLine p = ordered.get(i);
            buckets[i] = inventory.tryReserve(p.skuId(), p.nodeId(), p.qty());
            if (buckets[i] < 0) {
                throw new OutOfStockException(
                        "Stock changed while reserving " + p.skuId() + " at " + p.nodeId());
            }
        }

        // 5. Write the receipt: header + one line per (sku, node), remembering the bucket.
        ReservationRepository.Created created =
                reservations.insertActive(request.shipLat(), request.shipLon(), holdSeconds);
        for (int i = 0; i < ordered.size(); i++) {
            PlannedLine p = ordered.get(i);
            reservations.insertLine(created.id(), p.skuId(), p.nodeId(), buckets[i], p.qty());
        }

        // 6. "Why this node": explain the decision from the SAME snapshot, saved with the hold.
        AllocationExplainer.Explanation why = AllocationExplainer.explain(request.shipLat(), request.shipLon(),
                demand, stock, plan, greedy.plan(request.shipLat(), request.shipLon(), demand, stock).orElse(null));
        reservations.saveExplanation(created.id(), json.writeValueAsString(why));

        // 7. Build the response. The transaction COMMITS when this method returns.
        List<ReserveResponse.Line> lines = ordered.stream()
                .map(p -> new ReserveResponse.Line(p.skuId(), p.nodeId(), p.qty()))
                .toList();
        return new ReserveResponse(created.id(), "ACTIVE", created.expiresAt(), lines);
    }

    /** GET /reservations/{id}/explanation: the stored reasons, as JSON. */
    public Optional<String> explanation(UUID reservationId) {
        return reservations.findExplanation(reservationId);
    }
}
