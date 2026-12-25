package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.service.*;
import com.fasterxml.jackson.databind.*;
import jakarta.persistence.EntityManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;

class OutboxIntegrationTest extends PostgresIntegrationTest {
    /** The settlement service tests that it can read this same file. */
    private static final Path CONTRACT = Path.of("contracts/execution-event.json");

    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;
    @Autowired private TransactionTemplate transaction;
    @Autowired private JdbcTemplate db;
    @Autowired private EntityManager entities;
    @Autowired private ObjectMapper json;
    @Autowired private Environment environment;

    @Test
    void everyExecutionHasOneUnpublishedEventInTheAgreedFormat() throws Exception {
        String symbol = newInstrument();
        submit("maker-1", symbol, OrderSide.SELL, 3);
        submit("maker-2", symbol, OrderSide.SELL, 3);
        submit("taker", symbol, OrderSide.BUY, 5);

        var rows = db.queryForList("""
                select e.id, e.quantity, e.executed_at, b.id as buy_order, s.client_id as seller, o.message_key, o.payload::text as payload, o.published_at
                from executions e join instruments i on i.id = e.instrument_id join orders b on b.id = e.buy_order_id join orders s on s.id = e.sell_order_id
                left join outbox_events o on o.execution_id = e.id where i.symbol = ?""", symbol);
        assertThat(rows).hasSize(2);
        for (var row : rows) {
            JsonNode event = json.readTree((String) row.get("payload"));
            assertThat(shape(event)).isEqualTo(shape(json.readTree(CONTRACT.toFile())));
            assertThat(event.get("executionId").asText()).isEqualTo(row.get("id").toString());
            assertThat(event.get("symbol").asText()).isEqualTo(symbol).isEqualTo(row.get("message_key"));
            assertThat(event.get("buyOrderId").asText()).isEqualTo(row.get("buy_order").toString());
            assertThat(event.get("buyClientId").asText()).isEqualTo("taker");
            assertThat(event.get("sellClientId").asText()).isEqualTo(row.get("seller"));
            assertThat(event.get("quantity").asLong()).isEqualTo(row.get("quantity"));
            assertThat(event.get("price").asText()).isEqualTo("100.25000000");
            assertThat(Instant.parse(event.get("executedAt").asText())).isEqualTo(((java.sql.Timestamp) row.get("executed_at")).toInstant());
            assertThat(row.get("published_at")).isNull();
        }
    }

    @Test
    void aRolledBackTradeLeavesNoEvent() {
        String symbol = newInstrument();
        submit("maker", symbol, OrderSide.SELL, 1);

        transaction.executeWithoutResult(status -> {
            submit("taker", symbol, OrderSide.BUY, 1);
            entities.flush();
            assertThat(eventCount(symbol)).isEqualTo(1);
            status.setRollbackOnly();
        });

        assertThat(eventCount(symbol)).isZero();
    }

    @Test
    void migrationCreatesEventsForExistingExecutions() throws Exception {
        db.execute("create database outbox_upgrade");
        String url = environment.getProperty("spring.datasource.url").replaceFirst("/[^/?]+(\\?|$)", "/outbox_upgrade$1");
        var upgrade = new JdbcTemplate(new DriverManagerDataSource(url, environment.getProperty("spring.datasource.username"), environment.getProperty("spring.datasource.password")));
        Flyway.configure().dataSource(upgrade.getDataSource()).target("3").load().migrate();
        upgrade.execute("""
                insert into instruments (id, symbol, name, asset_type, currency) values ('33333333-3333-4333-8333-333333333333', 'ACME', 'Acme', 'EQUITY', 'USD');
                insert into orders (id, client_id, client_order_id, instrument_id, side, order_type, original_quantity, filled_quantity, limit_price, status) values
                  ('11111111-1111-4111-8111-111111111111', 'buyer', '1', '33333333-3333-4333-8333-333333333333', 'BUY', 'LIMIT', 4, 4, 100.25, 'FILLED'),
                  ('22222222-2222-4222-8222-222222222222', 'seller', '1', '33333333-3333-4333-8333-333333333333', 'SELL', 'LIMIT', 4, 4, 100.25, 'FILLED');
                insert into executions (id, buy_order_id, sell_order_id, instrument_id, quantity, execution_price, executed_at) values
                  ('0b8e7a52-6f0c-4f57-9c55-0d6f1a3b2c4d', '11111111-1111-4111-8111-111111111111', '22222222-2222-4222-8222-222222222222',
                   '33333333-3333-4333-8333-333333333333', 4, 100.25, '2026-01-02T03:04:05.123456Z')""");

        Flyway.configure().dataSource(upgrade.getDataSource()).load().migrate();

        String payload = upgrade.queryForObject("select payload::text from outbox_events where published_at is null", String.class);
        assertThat(json.readTree(payload)).isEqualTo(json.readTree(CONTRACT.toFile()));
    }

    /** Field names with their JSON types, sorted. */
    private static List<String> shape(JsonNode event) {
        List<String> shape = new ArrayList<>();
        event.fields().forEachRemaining(field -> shape.add(field.getKey() + " " + field.getValue().getNodeType()));
        Collections.sort(shape);
        return shape;
    }

    private int eventCount(String symbol) { return db.queryForObject("select count(*) from outbox_events where message_key = ?", Integer.class, symbol); }

    private String newInstrument() {
        String symbol = "O" + UUID.randomUUID().toString().substring(0, 13).toUpperCase(Locale.ROOT);
        instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        return symbol;
    }

    private void submit(String client, String symbol, OrderSide side, long quantity) {
        orders.submit(new SubmitOrderCommand(client, symbol, symbol, side, OrderType.LIMIT, quantity, new BigDecimal("100.25")));
    }
}
