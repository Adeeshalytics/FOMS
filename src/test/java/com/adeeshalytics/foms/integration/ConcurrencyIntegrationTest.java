package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.service.*;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two kinds of test. The "round" tests race real HTTP requests many times. The "uncommitted" tests hold the first
 * transaction open, which turns the short window between unlocking and committing into a deterministic one.
 */
class ConcurrencyIntegrationTest extends PostgresIntegrationTest {
    private static final int ROUNDS = 200;

    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate db;
    @Autowired private TransactionTemplate transaction;
    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;
    @Autowired private EntityManager entities;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach void stopPool() { pool.shutdownNow(); }

    @Test
    void crossingBuyAndSellNeverBothRest() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String symbol = newInstrument();
            var responses = race(List.of(
                    () -> submit("buyer", symbol, "BUY", 10, "100"),
                    () -> submit("seller", symbol, "SELL", 10, "100")));

            assertThat(statuses(responses)).as("round %d", round).containsExactly(201, 201);
            assertThat(orderStatuses(symbol)).as("round %d", round).containsExactly("FILLED", "FILLED");
            assertThat(executedQuantity(symbol)).isEqualTo(10);
        }
    }

    @Test
    void concurrentTakersNeverOverfillOneRestingOrder() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String symbol = newInstrument();
            submit("maker", symbol, "SELL", 10, "100");
            List<Request> takers = new ArrayList<>();
            for (int i = 0; i < 4; i++) { String client = "taker-" + i; takers.add(() -> submit(client, symbol, "BUY", 5, "100")); }

            assertThat(statuses(race(takers))).as("round %d", round).containsOnly(201);
            assertThat(executedQuantity(symbol)).as("round %d", round).isEqualTo(10);
            // The maker and exactly two takers fill; the other two takers rest untouched.
            assertThat(orderStatuses(symbol)).containsExactly("ACCEPTED", "ACCEPTED", "FILLED", "FILLED", "FILLED");
        }
    }

    @Test
    void identicalFirstSubmissionsCreateOneOrderAndOneReplay() throws Exception {
        String symbol = newInstrument();
        for (int round = 0; round < ROUNDS; round++) {
            String client = "same-" + round;
            var responses = race(Collections.nCopies(2, () -> submit(client, symbol, "BUY", 1, "1")));

            assertThat(statuses(responses)).as("round %d", round).containsExactly(200, 201);
            assertThat(responses.get(0).getBody().get("id")).isEqualTo(responses.get(1).getBody().get("id"));
        }
        assertThat(orderStatuses(symbol)).hasSize(ROUNDS);
    }

    @Test
    void cancelRacingAFillHasOneWinner() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String symbol = newInstrument();
            Object makerId = submit("maker", symbol, "SELL", 10, "100").getBody().get("id");
            var responses = race(List.of(() -> submit("taker", symbol, "BUY", 10, "100"), () -> cancel(makerId)));

            assertThat(responses.get(0).getStatusCode().value()).as("round %d submit", round).isEqualTo(201);
            boolean cancelled = responses.get(1).getStatusCode().value() == 204;
            if (!cancelled) assertThat(responses.get(1).getStatusCode().value()).as("round %d cancel", round).isEqualTo(409);
            assertThat(orderStatuses(symbol)).isEqualTo(cancelled ? List.of("ACCEPTED", "CANCELLED") : List.of("FILLED", "FILLED"));
        }
    }

    @Test
    void amendRacingAFillHasOneWinner() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String symbol = newInstrument();
            Object makerId = submit("maker", symbol, "SELL", 10, "100").getBody().get("id");
            var responses = race(List.of(() -> submit("taker", symbol, "BUY", 10, "100"), () -> amend(makerId, 10, "105")));

            assertThat(responses.get(0).getStatusCode().value()).as("round %d submit", round).isEqualTo(201);
            boolean amended = responses.get(1).getStatusCode().value() == 200;
            if (!amended) assertThat(responses.get(1).getStatusCode().value()).as("round %d amend", round).isEqualTo(409);
            assertThat(orderStatuses(symbol)).isEqualTo(amended ? List.of("ACCEPTED", "ACCEPTED") : List.of("FILLED", "FILLED"));
        }
    }

    @Test
    void moreRequestsThanPooledConnectionsAllSucceed() throws Exception {
        // 40 requests on 40 instruments share a pool of 10. This stalls if one request ever needs two connections.
        List<Request> requests = new ArrayList<>();
        for (int i = 0; i < 40; i++) { String symbol = newInstrument(); requests.add(() -> submit("burst", symbol, "BUY", 1, "1")); }

        assertThat(statuses(race(requests))).containsOnly(201);
    }

    @Test
    void submitWaitsForAnUncommittedCrossingOrder() throws Exception {
        String symbol = newInstrument();
        var sell = whileUncommitted(() -> submitDirectly("buyer", symbol, OrderSide.BUY),
                () -> submit("seller", symbol, "SELL", 10, "100"));

        assertThat(sell.getStatusCode().value()).isEqualTo(201);
        assertThat(orderStatuses(symbol)).containsExactly("FILLED", "FILLED");
    }

    @Test
    void cancelSeesAFillCommittedWhileItWaited() throws Exception {
        String symbol = newInstrument();
        Object makerId = submit("maker", symbol, "SELL", 10, "100").getBody().get("id");
        var cancel = whileUncommitted(() -> submitDirectly("taker", symbol, OrderSide.BUY), () -> cancel(makerId));

        assertThat(cancel.getStatusCode().value()).isEqualTo(409);
        assertThat(cancel.getBody().get("message")).isEqualTo("only accepted orders can be cancelled");
        assertThat(orderStatuses(symbol)).containsExactly("FILLED", "FILLED");
    }

    @Test
    void amendSeesAFillCommittedWhileItWaited() throws Exception {
        String symbol = newInstrument();
        Object makerId = submit("maker", symbol, "SELL", 10, "100").getBody().get("id");
        var amend = whileUncommitted(() -> submitDirectly("taker", symbol, OrderSide.BUY), () -> amend(makerId, 20, "100"));

        assertThat(amend.getStatusCode().value()).isEqualTo(409);
        assertThat(amend.getBody().get("message")).isEqualTo("only accepted orders can be amended");
        assertThat(orderStatuses(symbol)).containsExactly("FILLED", "FILLED");
    }

    @Test
    void sameKeyOnTwoInstrumentsGivesTheLoserAConflict() throws Exception {
        // Different instruments mean different row locks, so only the unique constraint can decide this race.
        String first = newInstrument(), second = newInstrument();
        var loser = whileUncommitted(
                () -> orders.submit(new SubmitOrderCommand("reuser", second, first, OrderSide.BUY, OrderType.LIMIT, 10, new BigDecimal("100"))),
                () -> submit("reuser", second, "BUY", 10, "100"));

        assertConflict(loser, "INVALID_STATE", "client order ID was previously used with different details");
        assertThat(orderStatuses(second)).isEmpty();
    }

    @Test
    void duplicateInstrumentGivesTheLoserAConflict() throws Exception {
        String symbol = "DUP-" + System.nanoTime();
        var loser = whileUncommitted(
                () -> { instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01")); entities.flush(); },
                () -> exchange(HttpMethod.POST, "/api/v1/instruments", instrumentBody(symbol, "second")));

        assertConflict(loser, "INVALID_STATE", "instrument symbol already exists");
    }

    @Test
    void lostInstrumentUpdateIsAConflict() throws Exception {
        String symbol = newInstrument();
        var loser = whileUncommitted(
                () -> { instruments.update(symbol, "first", AssetType.EQUITY, "USD", true, new BigDecimal("0.01")); entities.flush(); },
                () -> exchange(HttpMethod.PUT, "/api/v1/instruments/" + symbol, instrumentBody(symbol, "second")));

        assertConflict(loser, "CONCURRENT_MODIFICATION", "the resource was changed by another request; reload it and try again");
        assertThat(instruments.findBySymbol(symbol).getName()).isEqualTo("first");
    }

    @Test
    void waitingTooLongForAnInstrumentIsRetryable() {
        String symbol = newInstrument();
        var response = transaction.execute(status -> {
            submitDirectly("holder", symbol, OrderSide.BUY);
            var waiter = pool.submit(() -> submit("waiter", symbol, "BUY", 10, "100"));
            try { return waiter.get(10, TimeUnit.SECONDS); }
            catch (Exception exception) { throw new AssertionError("no answer while the instrument stayed locked", exception); }
        });

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(response.getBody().get("code")).isEqualTo("BUSY");
        assertThat(orderStatuses(symbol)).containsExactly("ACCEPTED");
    }

    private static void assertConflict(ResponseEntity<Map<String, Object>> response, String code, String message) {
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody()).containsEntry("code", code).containsEntry("message", message);
    }

    private static Map<String, Object> instrumentBody(String symbol, String name) {
        return Map.of("symbol", symbol, "name", name, "assetType", "EQUITY", "currency", "USD", "tickSize", 0.01);
    }

    /** Starts {@code second} once {@code first} has run but not committed, and commits when second is blocked or finished. */
    private ResponseEntity<Map<String, Object>> whileUncommitted(Runnable first, Request second) throws Exception {
        Future<ResponseEntity<Map<String, Object>>> result = transaction.execute(status -> {
            first.run();
            var running = pool.submit(second);
            awaitBlockedOrDone(running);
            return running;
        });
        return result.get(30, TimeUnit.SECONDS);
    }

    private void awaitBlockedOrDone(Future<?> running) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!running.isDone() && db.queryForObject("select count(*) from pg_locks where not granted", Integer.class) == 0) {
            if (System.nanoTime() > deadline) throw new AssertionError("second request neither blocked nor finished");
            Thread.onSpinWait();
        }
    }

    /** Releases all requests together and returns their responses in request order. */
    private List<ResponseEntity<Map<String, Object>>> race(List<Request> requests) throws Exception {
        var start = new CyclicBarrier(requests.size());
        List<Future<ResponseEntity<Map<String, Object>>>> futures = new ArrayList<>();
        for (Request request : requests) futures.add(pool.submit(() -> { start.await(); return request.call(); }));
        List<ResponseEntity<Map<String, Object>>> responses = new ArrayList<>();
        for (var future : futures) responses.add(future.get(30, TimeUnit.SECONDS));
        return responses;
    }

    private interface Request extends Callable<ResponseEntity<Map<String, Object>>> { }

    private String newInstrument() {
        String symbol = "C" + UUID.randomUUID().toString().substring(0, 13).toUpperCase(Locale.ROOT);
        instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        return symbol;
    }

    private void submitDirectly(String client, String symbol, OrderSide side) {
        orders.submit(new SubmitOrderCommand(client, symbol, symbol, side, OrderType.LIMIT, 10, new BigDecimal("100")));
    }

    /** Uses the symbol as client order ID, so each client has one order per instrument. */
    private ResponseEntity<Map<String, Object>> submit(String client, String symbol, String side, long quantity, String price) {
        return exchange(HttpMethod.POST, "/api/v1/orders", Map.of("clientId", client, "clientOrderId", symbol, "symbol", symbol,
                "side", side, "orderType", "LIMIT", "quantity", quantity, "limitPrice", new BigDecimal(price)));
    }

    private ResponseEntity<Map<String, Object>> cancel(Object orderId) { return exchange(HttpMethod.DELETE, "/api/v1/orders/" + orderId, null); }

    private ResponseEntity<Map<String, Object>> amend(Object orderId, long quantity, String price) {
        return exchange(HttpMethod.PATCH, "/api/v1/orders/" + orderId, Map.of("quantity", quantity, "limitPrice", new BigDecimal(price)));
    }

    private ResponseEntity<Map<String, Object>> exchange(HttpMethod method, String path, Object body) {
        return http.exchange(path, method, new HttpEntity<>(body), new ParameterizedTypeReference<>() { });
    }

    private static List<Integer> statuses(List<? extends ResponseEntity<?>> responses) {
        return responses.stream().map(response -> response.getStatusCode().value()).sorted().toList();
    }

    private List<String> orderStatuses(String symbol) {
        return db.queryForList("select o.status from orders o join instruments i on i.id = o.instrument_id where i.symbol = ? order by o.status", String.class, symbol);
    }

    private long executedQuantity(String symbol) {
        return db.queryForObject("select coalesce(sum(e.quantity), 0) from executions e join instruments i on i.id = e.instrument_id where i.symbol = ?", Long.class, symbol);
    }
}
