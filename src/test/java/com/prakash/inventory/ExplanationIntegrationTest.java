package com.prakash.inventory;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Level 3 "why this node": every reservation can explain its allocation. */
class ExplanationIntegrationTest extends IntegrationTestBase {

    // Customer in Mumbai: ST-MUM is next door, WH-BLR ~850 km, WH-DEL ~1,150 km.
    private static final double MUMBAI_LAT = 19.07, MUMBAI_LON = 72.88;

    @Test
    void explainsWhyOneFartherNodeBeatsTwoNearerOnes() {
        String shoe = newSku("ST-MUM", 5, 0);   // nearest node has the shoe...
        addStock(shoe, "WH-BLR", 10, 0);
        String sock = newSku("WH-BLR", 10, 0);  // ...but only WH-BLR has both
        addStock(sock, "WH-DEL", 10, 0);

        Resp r = post("/reservations", key(), Map.of("shipLat", MUMBAI_LAT, "shipLon", MUMBAI_LON,
                "lines", List.of(Map.of("skuId", shoe, "qty", 1), Map.of("skuId", sock, "qty", 1))));
        assertThat(r.status()).isEqualTo(201);

        JsonNode why = explanation(r.field("reservationId"));
        assertThat(why.path("rule").asString()).contains("fewest shipments");
        assertThat(why.path("chosen").path("shipments").asInt()).isEqualTo(1);
        assertThat(why.path("greedy").path("shipments").asInt()).isEqualTo(2); // greedy: shoe from ST-MUM + sock from WH-BLR

        assertThat(node(why, "WH-BLR").path("decision").asString()).isEqualTo("CHOSEN");
        JsonNode mumbai = node(why, "ST-MUM");
        assertThat(mumbai.path("decision").asString()).isEqualTo("NOT_USED");
        assertThat(mumbai.path("why").asString()).contains("cannot ship the cart alone").contains(sock);
        assertThat(mumbai.path("km").asDouble()).isLessThan(node(why, "WH-BLR").path("km").asDouble()); // nearer, still not used
        assertThat(node(why, "WH-DEL").path("decision").asString()).isEqualTo("NOT_USED");
    }

    @Test
    void unknownReservationIs404() {
        int status = http.get().uri("/reservations/" + UUID.randomUUID() + "/explanation")
                .exchange((rq, rs) -> rs.getStatusCode().value());
        assertThat(status).isEqualTo(404);
    }

    private JsonNode explanation(String reservationId) {
        String body = http.get().uri("/reservations/" + reservationId + "/explanation").retrieve().body(String.class);
        return json.readTree(body);
    }

    private static JsonNode node(JsonNode why, String nodeId) {
        for (JsonNode n : why.path("nodes")) {
            if (n.path("node").asString().equals(nodeId)) return n;
        }
        throw new AssertionError("node " + nodeId + " not in explanation: " + why);
    }
}
