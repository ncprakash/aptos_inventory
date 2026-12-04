import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Definition-of-Done harness: runs every DoD line against the running stack and prints PASS/FAIL.
 *
 *   docker compose up -d --build
 *   java harness/DodHarness.java            (JDK 22+; add --kill to kill -9 app1 mid-run)
 *
 * Phases (one file each): Catalog -> AllocationCheck -> LoadTest -> Checks.
 * Api = HTTP calls, Db = SQL through "docker compose exec postgres psql".
 */
public class DodHarness {

    static final int CUSTOMERS = 5000, SKUS = 50, UNITS = 1200, REPLAYS = 500, CARTS = 1000;

    private static final List<String> summary = new ArrayList<>();
    private static boolean allPassed = true;

    public static void main(String[] args) {
        List<String> opts = List.of(args);
        boolean kill = opts.contains("--kill");
        if (opts.contains("--base")) Api.base = opts.get(opts.indexOf("--base") + 1);
        // Every run gets its own SKUs (H<time>-S01..S50), so runs never mix.
        String run = "H" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMddHHmmss"));
        System.out.println("DoD harness run " + run + (kill ? " (with kill -9 of app1)" : ""));

        Api.checkBothReplicasUp();
        Map<String, int[]> initial = Catalog.create(run);
        AllocationCheck.run(run);
        LoadTest.Result load = LoadTest.run(run, kill);
        Checks.waitForSagas(run);
        Checks.replay(run, load);
        Checks.waitForReservedZero(run, load);
        Checks.invariants(run, initial);
        if (kill) Db.compose("start", "app1");

        System.out.println("\n========== Definition of Done, run " + run + " ==========");
        summary.forEach(System.out::println);
        System.out.println(allPassed ? "\nALL CHECKS PASSED" : "\nSOME CHECKS FAILED");
        System.exit(allPassed ? 0 : 1);
    }

    /** Records one DoD line's result. */
    static void check(String what, boolean ok, String detail) {
        String line = String.format("  %s  %-55s %s", ok ? "PASS" : "FAIL", what, detail);
        System.out.println(line);
        summary.add(line);
        allPassed &= ok;
    }
}
