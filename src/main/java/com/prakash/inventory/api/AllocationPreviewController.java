package com.prakash.inventory.api;

import com.prakash.inventory.allocation.Allocator;
import com.prakash.inventory.allocation.GreedyAllocator;
import com.prakash.inventory.allocation.Geo;
import com.prakash.inventory.allocation.NodeStock;
import com.prakash.inventory.allocation.PlannedLine;
import com.prakash.inventory.common.OutOfStockException;
import com.prakash.inventory.reservation.InventoryRepository;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * POST /allocations/preview: "where WOULD this cart ship from?" - for both strategies.
 * Reads stock, reserves NOTHING (no write, so no Idempotency-Key).
 * Used by the harness to print the greedy split-shipment baseline next to ours.
 */
@RestController
public class AllocationPreviewController {

    public record Plan(int shipments, double distanceKm, List<ReserveResponse.Line> lines) {}

    public record PreviewResponse(Plan optimal, Plan greedy) {}

    private final InventoryRepository inventory;
    private final Allocator allocator;
    private final GreedyAllocator greedy = new GreedyAllocator();

    public AllocationPreviewController(InventoryRepository inventory, Allocator allocator) {
        this.inventory = inventory;
        this.allocator = allocator;
    }

    @PostMapping("/allocations/preview")
    public PreviewResponse preview(@Valid @RequestBody ReserveRequest request) {
        Map<String, Integer> demand = new TreeMap<>();
        request.lines().forEach(l -> demand.merge(l.skuId(), l.qty(), Integer::sum));
        List<NodeStock> stock = inventory.findSellableStock(demand.keySet());

        Map<String, Double> distance = new HashMap<>();
        stock.forEach(s -> distance.putIfAbsent(s.nodeId(),
                Geo.distanceKm(request.shipLat(), request.shipLon(), s.lat(), s.lon())));

        List<PlannedLine> ours = allocator.plan(request.shipLat(), request.shipLon(), demand, stock)
                .orElseThrow(() -> new OutOfStockException("Not enough stock for this cart"));
        List<PlannedLine> theirs = greedy.plan(request.shipLat(), request.shipLon(), demand, stock)
                .orElseThrow(() -> new OutOfStockException("Not enough stock for this cart"));
        return new PreviewResponse(toPlan(ours, distance), toPlan(theirs, distance));
    }

    private static Plan toPlan(List<PlannedLine> plan, Map<String, Double> distance) {
        List<ReserveResponse.Line> lines = plan.stream()
                .sorted(Comparator.comparing(PlannedLine::skuId).thenComparing(PlannedLine::nodeId))
                .map(p -> new ReserveResponse.Line(p.skuId(), p.nodeId(), p.qty()))
                .toList();
        double km = Math.round(Allocator.totalDistance(plan, distance) * 10) / 10.0;
        return new Plan(Allocator.countShipments(plan), km, lines);
    }
}
