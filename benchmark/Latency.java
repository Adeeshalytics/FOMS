import java.net.URI;
import java.net.http.*;
import java.util.*;

/** One client sending one request at a time over HTTP, so results show service time and not queueing. */
class Latency {
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static final int RUNS = 5, PER_RUN = 100, SWEEPS_PER_RUN = 10;
    static String base;
    static int sequence;

    interface Call { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        base = args[0];
        if (args.length > 1) { for (int i = 0; i < 20; i++) fillOne(); return; } // just enough traffic to log a query plan

        for (int i = 0; i < 200; i++) { rest(); fillOne(); }
        for (int i = 51; i <= 55; i++) sweep(i);
        for (int i = 0; i < 50; i++) { book(); statistics(); }

        System.out.printf("%-34s %8s %8s   %s%n", "scenario", "p50 ms", "p95 ms", "p50 of each run");
        measure("submit: rests, no match", RUNS, PER_RUN, i -> Latency::rest);
        measure("submit: fills against one order", RUNS, PER_RUN, i -> Latency::fillOne);
        measure("submit: sweeps 250 orders", RUNS, SWEEPS_PER_RUN, i -> () -> sweep(i + 1));
        measure("read: order book", RUNS, 20, i -> Latency::book);
        measure("read: instrument statistics", RUNS, 20, i -> Latency::statistics);
    }

    static void measure(String name, int runs, int perRun, java.util.function.IntFunction<Call> calls) throws Exception {
        List<Double> all = new ArrayList<>(), medians = new ArrayList<>();
        for (int run = 0; run < runs; run++) {
            List<Double> times = new ArrayList<>();
            for (int i = 0; i < perRun; i++) {
                Call call = calls.apply(run * perRun + i);
                long start = System.nanoTime();
                call.run();
                times.add((System.nanoTime() - start) / 1e6);
            }
            all.addAll(times);
            medians.add(percentile(times, 50));
        }
        System.out.printf("%-34s %8.2f %8.2f   %s%n", name, percentile(all, 50), percentile(all, 95),
                String.join(" ", medians.stream().map(m -> String.format("%.2f", m)).toList()));
    }

    static double percentile(List<Double> values, int percent) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get((int) Math.ceil(percent / 100.0 * sorted.size()) - 1);
    }

    static void rest() throws Exception { submit("S1", 1, "50.00", "\"filledQuantity\":0,"); }
    static void fillOne() throws Exception { submit("S1", 1, "105.00", "\"filledQuantity\":1,"); }
    static void sweep(int i) throws Exception { submit("SWEEP" + i, 250, "110.00", "\"filledQuantity\":250,"); }
    static void book() throws Exception { send(request("/api/v1/order-books/S1").build(), 200, "\"asks\":[{"); }
    static void statistics() throws Exception { send(request("/api/v1/statistics/instruments/S1").build(), 200, "\"symbol\":\"S1\""); }

    static void submit(String symbol, long quantity, String price, String expected) throws Exception {
        String body = """
                {"clientId":"benchmark","clientOrderId":"%d-%d","symbol":"%s","side":"BUY","orderType":"LIMIT","quantity":%d,"limitPrice":%s}"""
                .formatted(ProcessHandle.current().pid(), sequence++, symbol, quantity, price);
        send(request("/api/v1/orders").header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(), 201, expected);
    }

    static HttpRequest.Builder request(String path) { return HttpRequest.newBuilder(URI.create(base + path)); }

    /** Checks each response, so a scenario cannot look fast by failing or by matching nothing. */
    static void send(HttpRequest request, int status, String expected) throws Exception {
        var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != status || !response.body().contains(expected))
            throw new IllegalStateException(request.uri() + " returned " + response.statusCode() + " " + response.body());
    }
}
