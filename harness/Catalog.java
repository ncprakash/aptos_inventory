import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

/** Creates the run's 50 SKUs with ~1,200 sellable units, and builds random carts for them. */
class Catalog {

    /** The 5 nodes from the app's seed data; stores (ST-) hold less and keep safety stock. */
    private static final List<String> NODES = List.of("WH-BLR", "WH-DEL", "ST-MUM", "ST-CHN", "ST-KOL");

    /** Returns the starting stock: "sku|node" -> {on_hand, safety_stock}. */
    static Map<String, int[]> create(String run) {
        Random r = new Random(42);
        Map<String, int[]> stock = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder("BEGIN;\n");
        List<Object[]> rows = new ArrayList<>(); // sku, node, weight
        double totalWeight = 0;
        for (int s = 1; s <= DodHarness.SKUS; s++) {
            String sku = sku(run, s);
            sql.append("INSERT INTO skus (id, name, price_cents) VALUES ('%s', 'harness %d', %d);\n"
                    .formatted(sku, s, 500 + r.nextInt(5000)));
            List<String> nodes = new ArrayList<>(NODES);
            Collections.shuffle(nodes, r);
            for (String node : nodes.subList(0, 2 + r.nextInt(2))) { // each SKU at 2 or 3 nodes
                double weight = node.startsWith("WH") ? 3 + r.nextInt(6) : 1 + r.nextInt(3);
                rows.add(new Object[]{sku, node, weight});
                totalWeight += weight;
            }
        }
        int sellable = 0;
        for (Object[] row : rows) {
            int sell = Math.max(1, (int) Math.round((double) row[2] * DodHarness.UNITS / totalWeight));
            int safety = row[1].toString().startsWith("ST") ? 1 + r.nextInt(2) : 0;
            stock.put(row[0] + "|" + row[1], new int[]{sell + safety, safety});
            sellable += sell;
            sql.append("INSERT INTO inventory (sku_id, node_id, on_hand, safety_stock) VALUES ('%s', '%s', %d, %d);\n"
                    .formatted(row[0], row[1], sell + safety, safety));
        }
        Db.sql(sql.append("COMMIT;").toString());
        System.out.printf("Catalog: %d SKUs, %d stock rows, %d sellable units%n", DodHarness.SKUS, stock.size(), sellable);
        return stock;
    }

    /** A cart of `distinct` different SKUs, each qty 1..maxQty, shipped to a random place in India. */
    static String randomCart(Random r, String run, int distinct, int maxQty) {
        List<String> lines = new ArrayList<>();
        List<Integer> picked = new ArrayList<>();
        while (picked.size() < distinct) {
            int s = 1 + r.nextInt(DodHarness.SKUS);
            if (picked.contains(s)) continue;
            picked.add(s);
            lines.add("{\"skuId\":\"%s\",\"qty\":%d}".formatted(sku(run, s), 1 + r.nextInt(maxQty)));
        }
        return String.format(Locale.ROOT, "{\"shipLat\":%.4f,\"shipLon\":%.4f,\"lines\":[%s]}",
                9 + r.nextDouble() * 20, 72 + r.nextDouble() * 16, String.join(",", lines));
    }

    static String sku(String run, int n) {
        return "%s-S%02d".formatted(run, n);
    }
}
