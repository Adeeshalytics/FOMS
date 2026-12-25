package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.service.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

class ReadApiIntegrationTest extends PostgresIntegrationTest {
    @Autowired private TestRestTemplate http;
    @Autowired private JdbcTemplate db;
    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;

    @ParameterizedTest
    @ValueSource(strings = {"/orders", "/orders/{order}", "/orders/client/seller/{symbol}", "/orders/{order}/executions", "/executions", "/executions/{execution}"})
    void readsIncludeTheInstrumentSymbol(String path) {
        String symbol = newInstrument();
        UUID sell = submit("seller", symbol, OrderSide.SELL, 5, "100");
        UUID buy = submit("buyer", symbol, OrderSide.BUY, 5, "100");
        String execution = db.queryForObject("select id::text from executions where buy_order_id = ?", String.class, buy);

        var response = http.getForEntity("/api/v1" + path.replace("{order}", sell.toString()).replace("{symbol}", symbol).replace("{execution}", execution), JsonNode.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody().findValuesAsText("symbol")).contains(symbol);
    }

    @Test
    void orderBookShowsRemainingQuantityPerPrice() {
        String symbol = newInstrument();
        submit("a", symbol, OrderSide.SELL, 5, "101");
        submit("b", symbol, OrderSide.SELL, 7, "101");
        submit("c", symbol, OrderSide.BUY, 2, "101");

        JsonNode book = book(symbol);
        assertThat(book.get("bids")).isEmpty();
        assertThat(book.get("asks")).hasSize(1);
        assertThat(book.get("asks").get(0).get("quantity").asLong()).isEqualTo(10);
        assertThat(book.get("asks").get(0).get("orderCount").asInt()).isEqualTo(2);
    }

    @Test
    void orderBookShowsChangesMadeByAnotherInstance() {
        String symbol = newInstrument();
        UUID order = submit("a", symbol, OrderSide.BUY, 5, "99");
        db.update("update orders set status = 'CANCELLED', version = version + 1 where id = ?", order);

        assertThat(book(symbol).get("bids")).isEmpty();
    }

    @Test
    void statisticsCountAllAndActiveOrders() {
        String symbol = newInstrument();
        submit("a", symbol, OrderSide.SELL, 5, "100");
        submit("b", symbol, OrderSide.BUY, 5, "100"); // fills a
        submit("c", symbol, OrderSide.SELL, 5, "100");
        submit("d", symbol, OrderSide.BUY, 2, "100"); // partly fills c
        submit("e", symbol, OrderSide.BUY, 1, "90");

        JsonNode statistics = http.getForObject("/api/v1/statistics/instruments/" + symbol, JsonNode.class);
        assertThat(statistics.get("orderCount").asInt()).isEqualTo(5);
        assertThat(statistics.get("activeOrderCount").asInt()).isEqualTo(2);
        assertThat(statistics.get("executionCount").asInt()).isEqualTo(2);
    }

    private JsonNode book(String symbol) { return http.getForObject("/api/v1/order-books/" + symbol, JsonNode.class); }

    private String newInstrument() {
        String symbol = "R" + UUID.randomUUID().toString().substring(0, 13).toUpperCase(java.util.Locale.ROOT);
        instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        return symbol;
    }

    private UUID submit(String client, String symbol, OrderSide side, long quantity, String price) {
        return orders.submit(new SubmitOrderCommand(client, symbol, symbol, side, OrderType.LIMIT, quantity, new BigDecimal(price))).order().getId();
    }
}
