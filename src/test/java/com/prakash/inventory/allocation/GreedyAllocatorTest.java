package com.prakash.inventory.allocation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Pure unit tests for the Level 1 greedy allocator (still used as the baseline). */
class GreedyAllocatorTest {

    // Customer in Bengaluru
    private static final double LAT = 12.97, LON = 77.59;

    private final GreedyAllocator allocator = new GreedyAllocator();

    @Test
    void picksNearestNodeThatHasEverything() {
        List<NodeStock> stock = List.of(
                new NodeStock("A", "FAR", 28.61, 77.21, 10),   // Delhi
                new NodeStock("A", "NEAR", 13.08, 80.27, 10)); // Chennai

        Optional<List<PlannedLine>> plan = allocator.plan(LAT, LON, Map.of("A", 4), stock);

        assertThat(plan).contains(List.of(new PlannedLine("A", "NEAR", 4)));
    }

    @Test
    void skipsNearNodeThatIsTooSmallIfAFartherOneHasEverything() {
        List<NodeStock> stock = List.of(
                new NodeStock("A", "NEAR", 13.08, 80.27, 1),
                new NodeStock("A", "FAR", 28.61, 77.21, 10));

        assertThat(allocator.plan(LAT, LON, Map.of("A", 4), stock))
                .contains(List.of(new PlannedLine("A", "FAR", 4)));
    }

    @Test
    void splitsNearestFirstWhenNoSingleNodeHasEnough() {
        List<NodeStock> stock = List.of(
                new NodeStock("A", "FAR", 28.61, 77.21, 3),
                new NodeStock("A", "NEAR", 13.08, 80.27, 2));

        assertThat(allocator.plan(LAT, LON, Map.of("A", 4), stock))
                .contains(List.of(new PlannedLine("A", "NEAR", 2), new PlannedLine("A", "FAR", 2)));
    }

    @Test
    void returnsEmptyWhenTotalStockIsNotEnough() {
        List<NodeStock> stock = List.of(new NodeStock("A", "NEAR", 13.08, 80.27, 2));

        assertThat(allocator.plan(LAT, LON, Map.of("A", 3), stock)).isEmpty();
    }

    @Test
    void returnsEmptyWhenSkuIsNowhere() {
        assertThat(allocator.plan(LAT, LON, Map.of("A", 1), List.of())).isEmpty();
    }
}
