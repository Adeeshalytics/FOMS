package com.adeeshalytics.settlement.integration;

import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.*;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.assertThat;

/** Sends real Kafka messages to the running service and looks only at what ends up in PostgreSQL and in the dead-letter topic. */
@SpringBootTest
class SettlementIntegrationTest {
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");
    private static final String EXAMPLE_ID = "0b8e7a52-6f0c-4f57-9c55-0d6f1a3b2c4d";

    static { POSTGRES.start(); KAFKA.start(); }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired private JdbcTemplate db;
    @Autowired private KafkaTemplate<String, String> kafka;

    @Test
    void settlesTheAgreedExampleMessage() throws Exception {
        send(example(EXAMPLE_ID));
        await(() -> settled(EXAMPLE_ID));

        assertThat(db.queryForMap("select symbol, currency, buy_client_id, sell_client_id, quantity, price::text as price, executed_at from settlements where execution_id = ?::uuid", EXAMPLE_ID))
                .containsEntry("symbol", "ACME").containsEntry("currency", "USD").containsEntry("buy_client_id", "buyer").containsEntry("sell_client_id", "seller")
                .containsEntry("quantity", 4L).containsEntry("price", "100.25000000")
                .containsEntry("executed_at", java.sql.Timestamp.from(Instant.parse("2026-01-02T03:04:05.123456Z")));
        assertThat(ledger(EXAMPLE_ID)).containsExactly(
                "buyer CASH USD -401.00000000", "buyer SECURITY ACME 4.00000000",
                "seller CASH USD 401.00000000", "seller SECURITY ACME -4.00000000");
    }

    @Test
    void repeatedMessagesSettleOnce() throws Exception {
        String repeated = UUID.randomUUID().toString(), last = UUID.randomUUID().toString();
        for (int i = 0; i < 5; i++) send(example(repeated));
        send(example(last)); // same key, so same partition: once this is settled, all repeats were handled
        await(() -> settled(last));

        assertThat(ledger(repeated)).hasSize(4);
        assertThat(deadLetters(repeated)).isEmpty();
    }

    private static String example(String executionId) throws Exception {
        return Files.readString(Path.of("../contracts/execution-event.json")).replace(EXAMPLE_ID, executionId);
    }

    private void send(String message) throws Exception { kafka.send("executions", "ACME", message).get(); }

    private boolean settled(String executionId) { return db.queryForObject("select count(*) from settlements where execution_id = ?::uuid", Integer.class, executionId) == 1; }

    private List<String> ledger(String executionId) {
        return db.queryForList("select concat_ws(' ', client_id, asset_type, asset, amount) from ledger_entries where execution_id = ?::uuid order by 1", String.class, executionId);
    }

    /** All dead letters so far that contain the text. */
    private static List<ConsumerRecord<String, String>> deadLetters(String text) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (var consumer = new KafkaConsumer<>(Map.<String, Object>of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, UUID.randomUUID().toString(), ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"), new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor("executions.DLT").stream().map(info -> new org.apache.kafka.common.TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            var ends = consumer.endOffsets(partitions);
            while (partitions.stream().anyMatch(partition -> consumer.position(partition) < ends.get(partition)))
                for (var message : consumer.poll(Duration.ofMillis(200))) if (message.value().contains(text)) found.add(message);
        }
        return found;
    }

    private static void await(BooleanSupplier condition) {
        Instant deadline = Instant.now().plusSeconds(40);
        while (!condition.getAsBoolean()) {
            assertThat(Instant.now()).as("condition not met in 40 seconds").isBefore(deadline);
            try { Thread.sleep(100); } catch (InterruptedException exception) { throw new AssertionError(exception); }
        }
    }
}
