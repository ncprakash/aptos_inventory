package com.prakash.inventory.allocation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * "Why this node?" Turns one allocation decision into plain reasons, one per candidate node.
 * Pure function of what the allocator saw: the stock snapshot, the chosen plan and greedy's plan.
 */
public final class AllocationExplainer {

    public static final String RULE = "fewest shipments first, then shortest total distance";

    public record Plan(int shipments, double distanceKm, List<String> nodes) {}

    public record NodeReason(String node, double km, String decision, String why) {}

    public record Explanation(String rule, Plan chosen, Plan greedy, List<NodeReason> nodes, String note) {}

    private AllocationExplainer() {}

    public static Explanation explain(double lat, double lon, Map<String, Integer> demand, List<NodeStock> stock,
                                      List<PlannedLine> chosen, List<PlannedLine> greedy) {
        // Distance and sellable units per node, from the snapshot.
        Map<String, Double> km = new HashMap<>();
        Map<String, Map<String, Integer>> available = new TreeMap<>();
        for (NodeStock s : stock) {
            km.putIfAbsent(s.nodeId(), Geo.distanceKm(lat, lon, s.lat(), s.lon()));
            available.computeIfAbsent(s.nodeId(), n -> new TreeMap<>()).merge(s.skuId(), s.available(), Integer::sum);
        }
        Plan chosenPlan = plan(chosen, km);
        Map<String, String> shippedFrom = chosen.stream().collect(Collectors.groupingBy(PlannedLine::nodeId,
                TreeMap::new, Collectors.mapping(p -> p.skuId() + " x" + p.qty(), Collectors.joining(", "))));

        List<NodeReason> reasons = new ArrayList<>();
        for (String node : available.keySet()) {
            double d = round(km.get(node));
            if (shippedFrom.containsKey(node)) {
                reasons.add(new NodeReason(node, d, "CHOSEN", "ships " + shippedFrom.get(node)));
                continue;
            }
            Map<String, Integer> here = available.get(node);
            List<String> enough = new ArrayList<>(), short_ = new ArrayList<>();
            demand.forEach((sku, qty) -> {
                int has = here.getOrDefault(sku, 0);
                if (has >= qty) enough.add(sku);
                else short_.add(sku + " (" + has + " sellable, cart needs " + qty + ")");
            });
            String why;
            if (short_.isEmpty()) {
                why = "could ship the whole cart, but the chosen plan is better: %d shipment(s), %.1f km vs %.1f km here"
                        .formatted(chosenPlan.shipments(), chosenPlan.distanceKm(), d);
            } else if (!enough.isEmpty()) {
                why = "has " + String.join(", ", enough) + " but not " + String.join(", ", short_)
                        + ", so it cannot ship the cart alone; the chosen plan covers " + String.join(", ", enough)
                        + " with no more shipments and less or equal distance";
            } else {
                why = "not enough stock above safety stock: " + String.join(", ", short_);
            }
            reasons.add(new NodeReason(node, d, "NOT_USED", why));
        }
        reasons.sort(Comparator.comparing((NodeReason r) -> !r.decision().equals("CHOSEN")).thenComparingDouble(NodeReason::km));
        return new Explanation(RULE, chosenPlan, plan(greedy, km), reasons,
                "nodes with no sellable stock for this cart are not listed");
    }

    private static Plan plan(List<PlannedLine> lines, Map<String, Double> km) {
        if (lines == null) {
            return null;
        }
        List<String> nodes = new ArrayList<>(new TreeSet<>(lines.stream().map(PlannedLine::nodeId).toList()));
        return new Plan(Allocator.countShipments(lines), round(Allocator.totalDistance(lines, km)), nodes);
    }

    private static double round(double km) {
        return Math.round(km * 10) / 10.0;
    }
}
