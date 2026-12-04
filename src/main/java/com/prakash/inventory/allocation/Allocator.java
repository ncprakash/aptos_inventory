package com.prakash.inventory.allocation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Level 2 allocator: decides where each item ships from, for the WHOLE order.
 *
 * Goal, in this order:
 *   1. fewest shipments (= fewest distinct nodes used)
 *   2. then the smallest total distance (sum of each shipment's node -> customer distance)
 *
 * "Which nodes together cover the order with the fewest nodes" is the Set Cover problem
 * (NP-hard), so we search exactly, but with limits that keep real orders fast:
 *   - greedy runs first: its answer is the ceiling, so we are NEVER worse than greedy;
 *   - try group sizes 1, 2, 3 ... and stop at the first size that works;
 *   - nodes sorted nearest first, a branch is cut once its distance can't beat the best so far;
 *   - bitmasks: a branch is cut once the remaining nodes can't cover every SKU;
 *   - a hard cap on the number of groups looked at; if hit, return the best found so far.
 *
 * Time: about C(N,1)+...+C(N,K) groups x O(S) each, N = candidate nodes, S = SKUs, K = shipments.
 * Space: O(N x S).
 */
@Component
public class Allocator {

    private static final Logger log = LoggerFactory.getLogger(Allocator.class);

    /** Safety cap: never look at more groups than this for one order. */
    static final int MAX_STEPS = 50_000;

    private final GreedyAllocator greedy = new GreedyAllocator();

    /** One node, prepared for fast searching. */
    private record Candidate(String nodeId, double distanceKm, int[] available, long skuMask) {}

    /** Same signature as before, so ReservationService does not change. */
    public Optional<List<PlannedLine>> plan(double shipLat, double shipLon,
                                            Map<String, Integer> demand,
                                            List<NodeStock> stock) {
        // ---- 1. Greedy first: cheap, and the answer we must beat.
        Optional<List<PlannedLine>> greedyPlan = greedy.plan(shipLat, shipLon, demand, stock);
        if (greedyPlan.isEmpty()) {
            return Optional.empty(); // greedy only fails when total stock is short: nobody can do it
        }
        List<String> skus = new ArrayList<>(demand.keySet());
        if (skus.size() > 63) {
            return greedyPlan; // our bitmask is one long; such huge carts just use greedy
        }

        // ---- 2. Build the candidates: every node that stocks at least one SKU we need.
        List<Candidate> nodes = buildCandidates(shipLat, shipLon, skus, stock);
        int[] need = skus.stream().mapToInt(demand::get).toArray();
        long allSkus = (1L << skus.size()) - 1;

        Map<String, Double> distanceByNode = new HashMap<>();
        nodes.forEach(c -> distanceByNode.put(c.nodeId(), c.distanceKm()));
        int greedyShipments = countShipments(greedyPlan.get());
        double greedyDistance = totalDistance(greedyPlan.get(), distanceByNode);

        // ---- 3. Search group sizes 1 .. greedyShipments.
        Search search = new Search(nodes, need, allSkus);
        for (int size = 1; size <= greedyShipments; size++) {
            // Smaller than greedy: anything that works wins. Same size: must be strictly closer.
            double mustBeat = size < greedyShipments ? Double.POSITIVE_INFINITY : greedyDistance;
            int[] best = search.bestGroupOfSize(size, mustBeat);
            if (best != null) {
                return Optional.of(buildLines(skus, need, nodes, best));
            }
            if (search.capHit) {
                log.warn("Allocator hit its cap of {} steps; using greedy for this order", MAX_STEPS);
                break;
            }
        }
        return greedyPlan; // nothing beats greedy
    }

    // ------------------------------------------------------------------ the search

    /** Depth-first search over groups of nodes, with pruning. */
    private static final class Search {
        private final List<Candidate> nodes;
        private final int[] need;
        private final long allSkus;
        /** suffixMask[i] = OR of the SKU masks of nodes i..end (what is still reachable). */
        private final long[] suffixMask;
        private int steps;
        boolean capHit;

        // state of the current bestGroupOfSize call
        private int size;
        private double bestDistance;
        private int[] bestGroup;
        private final int[] current;

        Search(List<Candidate> nodes, int[] need, long allSkus) {
            this.nodes = nodes;
            this.need = need;
            this.allSkus = allSkus;
            this.current = new int[nodes.size()];
            this.suffixMask = new long[nodes.size() + 1];
            for (int i = nodes.size() - 1; i >= 0; i--) {
                suffixMask[i] = suffixMask[i + 1] | nodes.get(i).skuMask();
            }
        }

        /** Best (closest) group of exactly `size` nodes that can ship the whole order, or null. */
        int[] bestGroupOfSize(int size, double mustBeat) {
            this.size = size;
            this.bestDistance = mustBeat;
            this.bestGroup = null;
            dfs(0, 0, 0L, 0.0);
            return bestGroup;
        }

        /**
         * @param start   next node index we may pick (nodes are sorted nearest first)
         * @param picked  how many nodes are in the group so far
         * @param mask    which SKUs the group covers so far
         * @param distance total distance of the group so far
         */
        private void dfs(int start, int picked, long mask, double distance) {
            if (capHit || ++steps > MAX_STEPS) {
                capHit = true;
                return;
            }
            if (picked == size) {
                // Cheap check first (bitmask), then the real quantity check.
                if (mask == allSkus && hasEnoughStock(picked)) {
                    bestDistance = distance;
                    bestGroup = java.util.Arrays.copyOf(current, picked);
                }
                return;
            }
            int left = size - picked;
            for (int i = start; i <= nodes.size() - left; i++) {
                // Bound 1 (distance): the cheapest way to finish is to take the next `left`
                // nodes, which are the nearest remaining ones. If even that is not better, stop:
                // every later i is farther, so it is worse too.
                if (distance + lowerBound(i, left) >= bestDistance) {
                    return;
                }
                // Bound 2 (bitmask): even taking EVERY remaining node, some SKU is missing.
                if ((mask | suffixMask[i]) != allSkus) {
                    return;
                }
                current[picked] = i;
                Candidate c = nodes.get(i);
                dfs(i + 1, picked + 1, mask | c.skuMask(), distance + c.distanceKm());
            }
        }

        /** Sum of the distances of nodes from..from+count-1 (the nearest ones still available). */
        private double lowerBound(int from, int count) {
            double sum = 0;
            for (int j = from; j < from + count; j++) {
                sum += nodes.get(j).distanceKm();
            }
            return sum;
        }

        /** For every SKU, does the group hold at least the quantity needed? */
        private boolean hasEnoughStock(int picked) {
            for (int s = 0; s < need.length; s++) {
                int total = 0;
                for (int g = 0; g < picked; g++) {
                    total += nodes.get(current[g]).available()[s];
                }
                if (total < need[s]) {
                    return false;
                }
            }
            return true;
        }
    }

    // ------------------------------------------------------------------ helpers

    private static List<Candidate> buildCandidates(double lat, double lon, List<String> skus,
                                                   List<NodeStock> stock) {
        Map<String, Integer> skuIndex = new HashMap<>();
        for (int i = 0; i < skus.size(); i++) {
            skuIndex.put(skus.get(i), i);
        }
        Map<String, int[]> availableByNode = new HashMap<>();
        Map<String, Double> distanceByNode = new HashMap<>();
        for (NodeStock s : stock) {
            Integer idx = skuIndex.get(s.skuId());
            if (idx == null || s.available() <= 0) {
                continue; // a SKU this order doesn't need
            }
            availableByNode.computeIfAbsent(s.nodeId(), k -> new int[skus.size()])[idx] += s.available();
            distanceByNode.putIfAbsent(s.nodeId(), Geo.distanceKm(lat, lon, s.lat(), s.lon()));
        }
        List<Candidate> nodes = new ArrayList<>();
        availableByNode.forEach((nodeId, available) -> {
            long mask = 0;
            for (int i = 0; i < available.length; i++) {
                if (available[i] > 0) {
                    mask |= 1L << i;
                }
            }
            nodes.add(new Candidate(nodeId, distanceByNode.get(nodeId), available, mask));
        });
        // Nearest first (node id breaks ties, so results never depend on HashMap order).
        nodes.sort(Comparator.comparingDouble(Candidate::distanceKm).thenComparing(Candidate::nodeId));
        return nodes;
    }

    /** Turn the chosen group into lines: each SKU is taken from the group's nodes, nearest first. */
    private static List<PlannedLine> buildLines(List<String> skus, int[] need,
                                                List<Candidate> nodes, int[] group) {
        List<PlannedLine> lines = new ArrayList<>();
        for (int s = 0; s < skus.size(); s++) {
            int remaining = need[s];
            for (int g : group) { // group indexes are ascending = nearest first
                if (remaining == 0) {
                    break;
                }
                int take = Math.min(remaining, nodes.get(g).available()[s]);
                if (take > 0) {
                    lines.add(new PlannedLine(skus.get(s), nodes.get(g).nodeId(), take));
                    remaining -= take;
                }
            }
        }
        return lines;
    }

    /** Number of shipments = number of distinct nodes in the plan. */
    public static int countShipments(List<PlannedLine> plan) {
        Set<String> nodes = new HashSet<>();
        plan.forEach(l -> nodes.add(l.nodeId()));
        return nodes.size();
    }

    /** Sum over shipments of node -> customer distance. */
    public static double totalDistance(List<PlannedLine> plan, Map<String, Double> distanceByNode) {
        return plan.stream().map(PlannedLine::nodeId).distinct()
                .mapToDouble(distanceByNode::get).sum();
    }
}
