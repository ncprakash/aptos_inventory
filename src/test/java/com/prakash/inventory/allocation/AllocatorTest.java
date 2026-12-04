package com.prakash.inventory.allocation;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Level 2: "allocation beats greedy on the split-shipment test set".
 * Pure unit tests (no Spring, no DB): fast, and every answer is checked.
 */
class AllocatorTest {

    private final Allocator allocator = new Allocator();
    private final GreedyAllocator greedy = new GreedyAllocator();

    // Real cities from our seed data
    private static final double MUM_LAT = 19.08, MUM_LON = 72.88;
    private static final double BLR_LAT = 12.97, BLR_LON = 77.59;
    private static final double CHN_LAT = 13.08, CHN_LON = 80.27;
    private static final double DEL_LAT = 28.61, DEL_LON = 77.21;

    // ------------------------------------------------------------ worked examples

    @Test
    void wholeOrderFromOneNodeBeatsTwoNearerNodes() {
        // Customer in Mumbai wants a shoe and a bottle.
        // Greedy: shoe from ST-MUM (nearest), bottle from WH-BLR -> 2 shipments.
        // Better: WH-BLR has both -> 1 shipment.
        List<NodeStock> stock = List.of(
                new NodeStock("SHOE", "ST-MUM", MUM_LAT, MUM_LON, 4),
                new NodeStock("SHOE", "WH-BLR", BLR_LAT, BLR_LON, 100),
                new NodeStock("BOTTLE", "WH-BLR", BLR_LAT, BLR_LON, 50),
                new NodeStock("BOTTLE", "ST-CHN", CHN_LAT, CHN_LON, 18));
        Map<String, Integer> demand = new TreeMap<>(Map.of("SHOE", 1, "BOTTLE", 1));

        List<PlannedLine> greedyPlan = greedy.plan(MUM_LAT, MUM_LON, demand, stock).orElseThrow();
        List<PlannedLine> plan = allocator.plan(MUM_LAT, MUM_LON, demand, stock).orElseThrow();

        assertThat(Allocator.countShipments(greedyPlan)).isEqualTo(2);
        assertThat(Allocator.countShipments(plan)).isEqualTo(1);
        assertThat(plan).containsExactlyInAnyOrder(
                new PlannedLine("SHOE", "WH-BLR", 1), new PlannedLine("BOTTLE", "WH-BLR", 1));
    }

    @Test
    void w2BeatsW1PlusS7() {
        // The problem statement's example: A+B at W1 (nearest), C at S7, but W2 has A+B+C.
        List<NodeStock> stock = List.of(
                new NodeStock("A", "W1", 13.0, 77.6, 5),
                new NodeStock("B", "W1", 13.0, 77.6, 5),
                new NodeStock("C", "S7", 13.1, 77.7, 5),
                new NodeStock("A", "W2", 17.4, 78.5, 5),
                new NodeStock("B", "W2", 17.4, 78.5, 5),
                new NodeStock("C", "W2", 17.4, 78.5, 5));
        Map<String, Integer> demand = new TreeMap<>(Map.of("A", 1, "B", 1, "C", 1));

        List<PlannedLine> plan = allocator.plan(BLR_LAT, BLR_LON, demand, stock).orElseThrow();

        assertThat(plan).extracting(PlannedLine::nodeId).containsOnly("W2");
    }

    @Test
    void sameNumberOfShipmentsThenNearestWins() {
        // Both CHN and DEL can ship everything alone: pick the nearer one to Bengaluru.
        List<NodeStock> stock = List.of(
                new NodeStock("A", "DEL", DEL_LAT, DEL_LON, 5),
                new NodeStock("B", "DEL", DEL_LAT, DEL_LON, 5),
                new NodeStock("A", "CHN", CHN_LAT, CHN_LON, 5),
                new NodeStock("B", "CHN", CHN_LAT, CHN_LON, 5));
        Map<String, Integer> demand = new TreeMap<>(Map.of("A", 2, "B", 2));

        assertThat(allocator.plan(BLR_LAT, BLR_LON, demand, stock).orElseThrow())
                .extracting(PlannedLine::nodeId).containsOnly("CHN");
    }

    @Test
    void splitsAQuantityWhenNoNodeHasEnough() {
        List<NodeStock> stock = List.of(
                new NodeStock("A", "CHN", CHN_LAT, CHN_LON, 3),
                new NodeStock("A", "DEL", DEL_LAT, DEL_LON, 3));

        List<PlannedLine> plan = allocator.plan(BLR_LAT, BLR_LON, Map.of("A", 5), stock).orElseThrow();

        assertThat(plan).containsExactlyInAnyOrder(
                new PlannedLine("A", "CHN", 3), new PlannedLine("A", "DEL", 2));
    }

    @Test
    void notEnoughStockAnywhereIsEmpty() {
        List<NodeStock> stock = List.of(new NodeStock("A", "CHN", CHN_LAT, CHN_LON, 3));
        assertThat(allocator.plan(BLR_LAT, BLR_LON, Map.of("A", 4), stock)).isEmpty();
        assertThat(allocator.plan(BLR_LAT, BLR_LON, Map.of("A", 1, "B", 1), stock)).isEmpty();
    }

    // ------------------------------------------------------------ the split-shipment test set

    /**
     * 1,000 random orders over 8 random nodes. For every one we check:
     *   - the plan is valid (right quantities, never more than a node has);
     *   - it is never worse than greedy (shipments, then distance);
     *   - it is exactly as good as a brute-force search of ALL 2^8 node groups (truly optimal).
     * And across the set, it must be strictly better than greedy at least sometimes.
     */
    @Test
    void neverWorseThanGreedyAndAlwaysOptimalOnRandomOrders() {
        Random random = new Random(42); // fixed seed: same test set every run
        int strictlyBetter = 0;
        int fewerShipments = 0;

        for (int round = 0; round < 1000; round++) {
            Scenario sc = Scenario.random(random, 8, 1 + random.nextInt(4));

            Optional<List<PlannedLine>> greedyPlan = greedy.plan(sc.lat, sc.lon, sc.demand, sc.stock);
            Optional<List<PlannedLine>> plan = allocator.plan(sc.lat, sc.lon, sc.demand, sc.stock);
            Optional<double[]> optimum = sc.bruteForceBest();

            assertThat(plan.isPresent()).isEqualTo(greedyPlan.isPresent()).isEqualTo(optimum.isPresent());
            if (plan.isEmpty()) {
                continue;
            }
            sc.assertValid(plan.get());

            double[] mine = sc.score(plan.get());
            double[] theirs = sc.score(greedyPlan.get());
            assertThat(compare(mine, theirs)).as("never worse than greedy, round %d", round).isLessThanOrEqualTo(0);
            assertThat(mine[0]).as("optimal shipments, round %d", round).isEqualTo(optimum.get()[0]);
            assertThat(mine[1]).as("optimal distance, round %d", round).isCloseTo(optimum.get()[1],
                    org.assertj.core.data.Offset.offset(1e-6));

            if (compare(mine, theirs) < 0) strictlyBetter++;
            if (mine[0] < theirs[0]) fewerShipments++;
        }
        System.out.printf("Beat greedy on %d of 1000 orders (%d with fewer shipments)%n",
                strictlyBetter, fewerShipments);
        assertThat(fewerShipments).isPositive();
    }

    @Test
    void bigOrderStaysFastThanksToTheCap() {
        Random random = new Random(7);
        Scenario sc = Scenario.random(random, 200, 12); // 200 nodes, 12 SKUs: huge search space

        long start = System.nanoTime();
        Optional<List<PlannedLine>> plan = allocator.plan(sc.lat, sc.lon, sc.demand, sc.stock);
        long millis = (System.nanoTime() - start) / 1_000_000;

        assertThat(millis).isLessThan(500);
        plan.ifPresent(sc::assertValid);
        plan.ifPresent(p -> assertThat(compare(sc.score(p),
                sc.score(greedy.plan(sc.lat, sc.lon, sc.demand, sc.stock).orElseThrow()))).isLessThanOrEqualTo(0));
    }

    // ------------------------------------------------------------ helpers

    /** Lexicographic: fewer shipments first, then less distance. */
    private static int compare(double[] a, double[] b) {
        if (a[0] != b[0]) return Double.compare(a[0], b[0]);
        if (Math.abs(a[1] - b[1]) < 1e-6) return 0;
        return Double.compare(a[1], b[1]);
    }

    /** A random order + random stock, plus a brute-force solver to check against. */
    private record Scenario(double lat, double lon, Map<String, Integer> demand, List<NodeStock> stock,
                            Map<String, Double> distance) {

        static Scenario random(Random r, int nodeCount, int skuCount) {
            double lat = 8 + r.nextDouble() * 20, lon = 70 + r.nextDouble() * 20; // somewhere in India
            Map<String, Integer> demand = new TreeMap<>();
            for (int s = 0; s < skuCount; s++) {
                demand.put("SKU" + s, 1 + r.nextInt(4));
            }
            List<NodeStock> stock = new ArrayList<>();
            Map<String, Double> distance = new HashMap<>();
            for (int n = 0; n < nodeCount; n++) {
                String node = "N" + n;
                double nLat = 8 + r.nextDouble() * 20, nLon = 70 + r.nextDouble() * 20;
                distance.put(node, Geo.distanceKm(lat, lon, nLat, nLon));
                for (String sku : demand.keySet()) {
                    if (r.nextDouble() < 0.45) { // each node stocks ~half the SKUs
                        stock.add(new NodeStock(sku, node, nLat, nLon, 1 + r.nextInt(5)));
                    }
                }
            }
            return new Scenario(lat, lon, demand, stock, distance);
        }

        /** {shipments, distance} of a plan. */
        double[] score(List<PlannedLine> plan) {
            return new double[] {Allocator.countShipments(plan), Allocator.totalDistance(plan, distance)};
        }

        /** Exact quantities per SKU, and no node gives more than it has. */
        void assertValid(List<PlannedLine> plan) {
            Map<String, Integer> got = new HashMap<>();
            Map<String, Integer> used = new HashMap<>();
            for (PlannedLine l : plan) {
                assertThat(l.qty()).isPositive();
                got.merge(l.skuId(), l.qty(), Integer::sum);
                used.merge(l.skuId() + "@" + l.nodeId(), l.qty(), Integer::sum);
            }
            assertThat(got).isEqualTo(demand);
            for (NodeStock s : stock) {
                assertThat(used.getOrDefault(s.skuId() + "@" + s.nodeId(), 0)).isLessThanOrEqualTo(s.available());
            }
        }

        /** Try EVERY group of nodes; return the best {shipments, distance}. Only for small node counts. */
        Optional<double[]> bruteForceBest() {
            List<String> nodes = new ArrayList<>(distance.keySet());
            double[] best = null;
            for (int bits = 1; bits < (1 << nodes.size()); bits++) {
                double dist = 0;
                Map<String, Integer> available = new HashMap<>();
                for (int i = 0; i < nodes.size(); i++) {
                    if ((bits & (1 << i)) == 0) continue;
                    String node = nodes.get(i);
                    dist += distance.get(node);
                    for (NodeStock s : stock) {
                        if (s.nodeId().equals(node)) available.merge(s.skuId(), s.available(), Integer::sum);
                    }
                }
                boolean ok = demand.entrySet().stream()
                        .allMatch(e -> available.getOrDefault(e.getKey(), 0) >= e.getValue());
                double[] score = {Integer.bitCount(bits), dist};
                if (ok && (best == null || compare(score, best) < 0)) {
                    best = score;
                }
            }
            return Optional.ofNullable(best);
        }
    }
}
