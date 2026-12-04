import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** HTTP calls to the app (through Nginx). */
class Api {

    static String base = "http://localhost:8080";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    /** status 0 = no HTTP answer at all (connection refused, reset, timeout). */
    record Resp(int status, String body) {}

    static Resp post(String path, String key, String body) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) req.header("Idempotency-Key", key);
        try {
            HttpResponse<String> r = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            return new Resp(r.statusCode(), r.body());
        } catch (IOException | InterruptedException e) {
            return new Resp(0, e.toString());
        }
    }

    /** True when the answer did not come from the app (network error, Nginx 502-504, or still in progress). */
    static boolean shouldRetry(Resp r) {
        return r.status == 0 || r.status >= 502 || r.body.contains("REQUEST_IN_PROGRESS");
    }

    /** A well-behaved client: retries with the SAME Idempotency-Key, backing off up to 8 s, for 2 minutes. */
    static Resp postWithRetry(String path, String key, String body, int[] retries) {
        long deadline = System.currentTimeMillis() + 120_000, backoff = 500;
        Resp r = post(path, key, body);
        while (shouldRetry(r) && System.currentTimeMillis() < deadline) {
            synchronized (retries) { retries[0]++; }
            sleep(backoff);
            backoff = Math.min(8000, backoff * 2);
            r = post(path, key, body);
        }
        return r;
    }

    /** Waits until both replicas answer (X-Replica header), so the run really uses two. */
    static void checkBothReplicasUp() {
        Set<String> seen = new TreeSet<>();
        for (int i = 0; i < 20 && seen.size() < 2; i++) {
            try {
                HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/actuator/health")).build(),
                        HttpResponse.BodyHandlers.ofString());
                r.headers().firstValue("X-Replica").ifPresent(seen::add);
            } catch (IOException | InterruptedException e) {
                // not up yet
            }
            sleep(500);
        }
        if (seen.size() < 2) throw new IllegalStateException("Only " + seen + " answered at " + base + "; is the stack up?");
        System.out.println("Replicas serving: " + seen);
    }

    /** All values of "name": in a JSON text, in order (good enough for our flat responses). */
    static List<String> fields(String json, String name) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\"" + name + "\":\"?([^\",}]*)").matcher(json);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    static String field(String json, String name) {
        List<String> all = fields(json, name);
        return all.isEmpty() ? "" : all.get(0);
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
