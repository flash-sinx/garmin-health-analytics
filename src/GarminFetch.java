import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import com.sun.net.httpserver.HttpServer;

/** Minimal read-only Garmin Personal API collector. No third-party dependencies. */
public class GarminFetch {
    static final URI HOST = URI.create("https://personal.connectapi.garmin.com");
    static final String TOKEN = "/personalapitoken-service/personal-api/personal-api-key/token";
    static final ZoneId DEFAULT_ZONE = ZoneId.of("UTC");
    record Metric(String name, String route) {}
    static final List<Metric> METRICS = List.of(
        new Metric("sleep", "/sleep-service/sleep/dailySleepSummariesByDate?startDate=%s&endDate=%s"),
        new Metric("hrv", "/hrv-service/hrv/daily/%s/%s"),
        new Metric("wellness", "/usersummary-service/v2/dailysummaries?startDate=%s&endDate=%s"),
        new Metric("steps", "/usersummary-service/stats/steps/daily/%s/%s"),
        new Metric("stress", "/usersummary-service/stats/stress/daily/%s/%s"),
        new Metric("body-battery", "/wellness-service/wellness/bodyBattery/reports/daily?startDate=%s&endDate=%s"),
        new Metric("vo2-max", "/metrics-service/metrics/maxmet/daily/%s/%s")
    );
    static class Client {
        final URI host;
        final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NEVER).build();
        Client(URI host) { this.host = host; }
        HttpResponse<String> send(String route, String auth, boolean post) throws Exception {
            var req = HttpRequest.newBuilder(host.resolve(route)).timeout(Duration.ofSeconds(60))
                .header("Authorization", auth).header("Accept", "*/*");
            if (post) req.POST(HttpRequest.BodyPublishers.noBody()); else req.GET();
            for (int attempt = 0; attempt < 4; attempt++) {
                HttpResponse<String> result;
                try { result = http.send(req.build(), HttpResponse.BodyHandlers.ofString()); }
                catch (java.io.IOException e) {
                    if (attempt == 3) throw new IllegalStateException("Network request failed");
                    Thread.sleep(1000L << attempt); continue;
                }
                int status = result.statusCode();
                if ((status == 429 || status >= 500) && attempt < 3) {
                    long delay = status == 429 ? 60 : 2L << attempt;
                    try { delay = Math.max(delay, Long.parseLong(result.headers()
                        .firstValue("Retry-After").orElse("0"))); } catch (NumberFormatException ignored) {}
                    if (delay > 300) throw new IllegalStateException("Retry delay exceeds run budget");
                    Thread.sleep(delay * 1000); continue;
                }
                return result;
            }
            throw new IllegalStateException("Retry budget exhausted");
        }
        String token(String key) throws Exception {
            var r = send(TOKEN, "ApiKey " + key, true);
            if (r.statusCode() < 200 || r.statusCode() >= 300)
                throw new IllegalStateException("Token request HTTP " + r.statusCode());
            String token = r.body().strip();
            // Official endpoint returns a plain JWT; never print it.
            if (!token.matches("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"))
                throw new IllegalStateException("Unexpected token format");
            return token;
        }
    }
    static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
    static void collect(Client client, String token, LocalDate start, LocalDate end, Path out) throws Exception {
        Files.createDirectories(out);
        List<String> status = new ArrayList<>();
        status.add("metric\tstart\tend\thttp_status\tresult");
        boolean partial = false;
        for (LocalDate from = start; !from.isAfter(end); from = from.plusDays(28)) {
            LocalDate to = from.plusDays(27).isAfter(end) ? end : from.plusDays(27);
            for (Metric metric : METRICS) {
                String result = "error";
                int httpStatus = 0;
                try {
                    var response = client.send(metric.route.formatted(from, to), "Bearer " + token, false);
                    httpStatus = response.statusCode();
                    String content = response.body().strip();
                    if (httpStatus == 204 || (httpStatus == 200 &&
                            (content.isEmpty() || content.equals("null") || content.equals("[]")))) {
                        result = "no_data";
                    } else if (httpStatus == 200 && (content.startsWith("{") || content.startsWith("["))) {
                        Path dst = out.resolve(metric.name + "_" + from + "_" + to + ".json");
                        Path temp = Files.createTempFile(out, metric.name, ".tmp");
                        Files.writeString(temp, content, StandardCharsets.UTF_8);
                        Files.move(temp, dst, StandardCopyOption.REPLACE_EXISTING);
                        result = "received";
                    }
                } catch (InterruptedException interrupted) { throw interrupted; }
                  catch (Exception ignored) { result = "request_error"; }
                if (!result.equals("received") && !result.equals("no_data")) partial = true;
                status.add(metric.name + "\t" + from + "\t" + to + "\t" + httpStatus + "\t" + result);
                Files.write(out.resolve("coverage.tsv"), status, StandardCharsets.UTF_8);
            }
        }
        if (partial) throw new IllegalStateException("Partial collection; inspect coverage.tsv privately");
    }
    static void selfTest() throws Exception {
        var server = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String route = exchange.getRequestURI().getPath();
            boolean tokenRequest = route.equals(TOKEN);
            String expected = tokenRequest ? "ApiKey fake-test-key" : "Bearer fake.test.jwt";
            boolean authorized = expected.equals(exchange.getRequestHeaders().getFirst("Authorization"));
            boolean empty = route.contains("hrv-service");
            byte[] body = (tokenRequest ? "fake.test.jwt" : "[{\"synthetic\":true}]").getBytes(StandardCharsets.UTF_8);
            int code = !authorized ? 401 : empty ? 204 : 200;
            exchange.sendResponseHeaders(code, code == 204 ? -1 : body.length);
            if (code != 204) exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        Path temp = Files.createTempDirectory("garmin-test-");
        try {
            Client mock = new Client(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
            var token = mock.token("fake-test-key");
            collect(mock, token, LocalDate.parse("2026-01-01"), LocalDate.parse("2026-01-02"), temp);
            String coverage = Files.readString(temp.resolve("coverage.tsv"));
            if (!coverage.contains("204\tno_data") || !coverage.contains("200\treceived"))
                throw new AssertionError("Coverage test failed");
            if (Files.exists(temp.resolve("hrv_2026-01-01_2026-01-02.json")))
                throw new AssertionError("Empty result must not become measurement");
            System.out.println("Synthetic smoke test passed: token, collection, no-data handling.");
        } finally {
            server.stop(0);
            try (var paths = Files.walk(temp)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }
    public static void main(String[] args) {
        try {
            if (args.length == 1 && args[0].equals("--self-test")) { selfTest(); return; }
            String key = env("GARMIN_API_KEY", "");
            if (key.isEmpty()) throw new IllegalStateException("GARMIN_API_KEY is not configured");
            ZoneId zone = ZoneId.of(env("GARMIN_TIME_ZONE", DEFAULT_ZONE.getId()));
            LocalDate today = LocalDate.now(zone);
            LocalDate end = LocalDate.parse(env("GARMIN_END_DATE", today.toString()));
            LocalDate start = LocalDate.parse(env("GARMIN_START_DATE", end.minusDays(6).toString()));
            if (start.isAfter(end) || end.isAfter(today) || start.plusDays(365).isBefore(end))
                throw new IllegalArgumentException("Invalid date range; maximum 366 days through today");
            var client = new Client(HOST);
            collect(client, client.token(key), start, end, Path.of("output"));
            System.out.println("Collection completed. Results are private; no values printed.");
        } catch (Exception error) {
            // Never print server bodies, credentials, routes, or raw exception details.
            System.err.println("Garmin collection did not complete. Check secret configuration and private coverage file.");
            System.exit(1);
        }
    }
}
