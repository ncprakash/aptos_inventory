package com.prakash.inventory.allocation;


import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decides WHERE each item is taken from. It only reads a stock snapshot and
 * returns a plan; it never writes. (The plan may be stale by the time we
 * reserve; the conditional UPDATE is what actually guarantees correctness.)
 *
 * Level 1 strategy = greedy "nearest node per SKU":
 *   1. Prefer the nearest node that can supply the WHOLE quantity.
 *   2. Otherwise split the quantity across nodes, nearest first.
 *   3. If total stock is not enough, the cart cannot be served.
 *
 * Known weakness: deciding per SKU can split an order into more shipments than
 * needed, e.g. A+B from W1 and C from S7, when W2 has all three.
 *
 * Level 2: no longer used on its own. {@link Allocator} runs it first, as a cheap
 * starting answer and as the ceiling the smarter search must beat.
 */
public class GreedyAllocator {

    /**
     * @param demand qty wanted per SKU (duplicates already merged)
     * @param stock  sellable stock per (sku, node), only rows with available > 0
     * @return the plan, or empty if some SKU does not have enough total stock
     */
    public Optional<List<PlannedLine>> plan(double shipLat, double shipLon,
                                            Map<String, Integer> demand,
                                            List<NodeStock> stock) {
        List<PlannedLine> plan = new ArrayList<>();

        for (Map.Entry<String, Integer> want : demand.entrySet()) {
            String skuId = want.getKey();
            int needed = want.getValue();

            // All nodes that have this SKU, nearest first.
            List<NodeStock> candidates = stock.stream()
                    .filter(s -> s.skuId().equals(skuId))
                    .sorted(Comparator.comparingDouble(
                            (NodeStock s) -> Geo.distanceKm(shipLat, shipLon, s.lat(), s.lon())))
                    .toList();

            // 1. Nearest node that has everything for this SKU.
            Optional<NodeStock> single = candidates.stream()
                    .filter(s -> s.available() >= needed)
                    .findFirst();
            if (single.isPresent()) {
                plan.add(new PlannedLine(skuId, single.get().nodeId(), needed));
                continue;
            }

            // 2. Split across nodes, nearest first.
            int remaining = needed;
            for (NodeStock s : candidates) {
                if (remaining == 0) break;
                int take = Math.min(remaining, s.available());
                plan.add(new PlannedLine(skuId, s.nodeId(), take));
                remaining -= take;
            }

            // 3. Not enough stock anywhere.
            if (remaining > 0) {
                return Optional.empty();
            }
        }
        return Optional.of(plan);
    }
}
