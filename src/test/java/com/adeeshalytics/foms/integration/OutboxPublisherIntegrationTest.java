package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.service.*;
import com.fasterxml.jackson.databind.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.kafka.KafkaContainer;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "foms.outbox.publish=true")
@DirtiesContext // stops this publisher, which would otherwise publish the events of other test classes
class OutboxPublisherIntegrationTest extends PostgresIntegrationTest {
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");

    static { KAFKA.start(); }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) { registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers); }

    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;
    @Autowired private JdbcTemplate db;
    @Autowired private ObjectMapper json;

    @Test
    void publishesEachEventAndMarksIt() throws Exception {
        String symbol = newInstrument();
        trade(symbol, 1);
        trade(symbol, 2);

        await(() -> unpublished(symbol) == 0);

        var stored = db.queryForList("select payload::text from outbox_events where message_key = ?", String.class, symbol);
        assertThat(received(symbol, 2)).isEqualTo(Set.of(parse(stored.get(0)), parse(stored.get(1))));
    }

    @Test
    void tradingContinuesWhileKafkaIsDownAndEventsFollowLater() {
        String symbol = newInstrument();
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(KAFKA.getContainerId()).exec();
        try {
            trade(symbol, 1);
            pause(Duration.ofSeconds(12)); // longer than the producer's own delivery timeout
            trade(symbol, 2);
            assertThat(unpublished(symbol)).isEqualTo(2);
        } finally { docker.unpauseContainerCmd(KAFKA.getContainerId()).exec(); }

        await(() -> unpublished(symbol) == 0);

        assertThat(received(symbol, 2)).hasSize(2);
    }

    private void trade(String symbol, int number) {
        submit("maker", symbol, number, OrderSide.SELL);
        submit("taker", symbol, number, OrderSide.BUY);
    }

    private void submit(String client, String symbol, int number, OrderSide side) {
        orders.submit(new SubmitOrderCommand(client, symbol + number, symbol, side, OrderType.LIMIT, 1, new BigDecimal("100")));
    }

    private int unpublished(String symbol) { return db.queryForObject("select count(*) from outbox_events where message_key = ? and published_at is null", Integer.class, symbol); }

    private JsonNode parse(String payload) {
        try { return json.readTree(payload); } catch (Exception exception) { throw new AssertionError(exception); }
    }

    /** Distinct events for the symbol, read from the start of the topic. Delivery is at-least-once, so repeats are normal. */
    private Set<JsonNode> received(String symbol, int expected) {
        Set<JsonNode> received = new HashSet<>();
        try (var consumer = new KafkaConsumer<>(Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, UUID.randomUUID().toString(), ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"), new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of("executions"));
            Instant deadline = Instant.now().plusSeconds(20);
            while (received.size() < expected && Instant.now().isBefore(deadline))
                for (var message : consumer.poll(Duration.ofMillis(200))) if (symbol.equals(message.key())) received.add(parse(message.value()));
        }
        return received;
    }

    private static void await(BooleanSupplier condition) {
        Instant deadline = Instant.now().plusSeconds(30);
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("condition not met in 30 seconds").isBefore(deadline);
            pause(Duration.ofMillis(50));
        }
    }

    private static void pause(Duration duration) {
        try { Thread.sleep(duration); } catch (InterruptedException exception) { throw new AssertionError(exception); }
    }

    private String newInstrument() {
        String symbol = "K" + UUID.randomUUID().toString().substring(0, 13).toUpperCase(Locale.ROOT);
        instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        return symbol;
    }
}
