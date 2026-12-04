import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Talks to PostgreSQL through "docker compose exec postgres psql", so no JDBC driver is needed. */
class Db {

    /** Runs SQL; returns one string per result row, columns separated by '|'. */
    static List<String> sql(String query) {
        String out = run(query, "exec", "-T", "postgres", "psql", "-U", "inventory", "-d", "inventory",
                "-v", "ON_ERROR_STOP=1", "-q", "-At", "-F", "|", "-f", "-");
        List<String> rows = new ArrayList<>();
        for (String line : out.split("\\R")) if (!line.isBlank()) rows.add(line.trim());
        return rows;
    }

    static int num(String query) {
        return Integer.parseInt(sql(query).get(0));
    }

    /** Runs "docker compose <args>", e.g. compose("kill", "-s", "SIGKILL", "app1"). */
    static String compose(String... args) {
        return run(null, args);
    }

    /** Runs "docker compose <args>", feeding `stdin` to it; fails loudly on a non-zero exit. */
    private static String run(String stdin, String... args) {
        List<String> cmd = new ArrayList<>(List.of("docker", "compose"));
        cmd.addAll(List.of(args));
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            if (stdin != null) p.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
            p.getOutputStream().close();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IllegalStateException(String.join(" ", cmd) + " failed:\n" + out);
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Could not run docker compose (is Docker running?)", e);
        }
    }
}
