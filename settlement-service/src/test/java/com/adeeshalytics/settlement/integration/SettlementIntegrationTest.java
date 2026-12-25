package com.adeeshalytics.settlement.integration;

import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.*;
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
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = "spring.datasource.hikari.connection-timeout=500") // short, so that an outage outlasts all normal retries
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
    void repeatedMessagesSettleOnceAndAreLogged(CapturedOutput output) throws Exception {
        String repeated = UUID.randomUUID().toString(), last = UUID.randomUUID().toString();
        for (int i = 0; i < 5; i++) send(example(repeated));
        send(example(last)); // same key, so same partition: once this is settled, all repeats were handled
        await(() -> settled(last));

        assertThat(ledger(repeated)).hasSize(4);
        assertThat(output.getOut().split("Already settled, ignored: " + repeated, -1)).as("log lines").hasSize(4 + 1);
        assertThat(deadLetters(repeated)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not json", "{}", "null", "\"version\": 2", "\"quantity\": 0", "\"price\": \"0\"", "\"price\": \"1.123456789\"", "\"symbol\": null"})
    void anInvalidMessageGoesStraightToDeadLettersAndDoesNotBlockOthers(String defect) throws Exception {
        String bad = UUID.randomUUID().toString(), next = UUID.randomUUID().toString();
        String field = defect.contains(":") ? defect.substring(0, defect.indexOf(':')) : null;
        // The marker in the key identifies messages that have no readable ID.
        kafka.send("executions", 0, bad, field == null ? defect : example(bad).replaceFirst(field + ": [^\n]*?(,?\n)", defect + "$1")).get();
        Instant sent = Instant.now();
        kafka.send("executions", 0, "ACME", example(next)).get();

        await(() -> settled(next));

        assertThat(Duration.between(sent, Instant.now())).as("no retries").isLessThan(Duration.ofSeconds(1));
        assertThat(deadLetters(bad)).hasSize(1);
        assertThat(ledger(bad)).isEmpty();
    }

    @Test
    void anUnexpectedErrorIsRetriedAndThenDeadLettered() throws Exception {
        String bad = UUID.randomUUID().toString(), next = UUID.randomUUID().toString();
        Instant sent = Instant.now();
        send(example(bad).replace("ACME", "X".repeat(33))); // valid message, but too long for the column
        send(example(next));

        await(() -> settled(next));

        assertThat(Duration.between(sent, Instant.now())).as("three retries after 1, 2 and 4 seconds").isGreaterThan(Duration.ofSeconds(7));
        assertThat(deadLetters(bad)).hasSize(1);
        assertThat(ledger(bad)).isEmpty();
    }

    @Test
    void aDatabaseOutageDelaysSettlementButDeadLettersNothing() throws Exception {
        String during = UUID.randomUUID().toString();
        var admin = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/postgres"), POSTGRES.getUsername(), POSTGRES.getPassword()));
        admin.execute("alter database " + POSTGRES.getDatabaseName() + " allow_connections false");
        try {
            admin.queryForList("select pg_terminate_backend(pid) from pg_stat_activity where datname = ?", POSTGRES.getDatabaseName());
            send(example(during));
            Thread.sleep(15_000); // longer than all retries of an unexpected error
        } finally { admin.execute("alter database " + POSTGRES.getDatabaseName() + " allow_connections true"); }

        await(() -> settled(during));

        assertThat(ledger(during)).hasSize(4);
        assertThat(deadLetters(during)).isEmpty();
    }

    private static String example(String executionId) throws Exception {
        return Files.readString(Path.of("../contracts/execution-event.json")).replace(EXAMPLE_ID, executionId);
    }

    private void send(String message) throws Exception { kafka.send("executions", "ACME", message).get(); }

    private boolean settled(String executionId) { return db.queryForObject("select count(*) from settlements where execution_id = ?::uuid", Integer.class, executionId) == 1; }

    private List<String> ledger(String executionId) {
        return db.queryForList("select concat_ws(' ', client_id, asset_type, asset, amount) from ledger_entries where execution_id = ?::uuid order by 1", String.class, executionId);
    }

    /** All dead letters so far whose key or value contains the text. */
    private static List<ConsumerRecord<String, String>> deadLetters(String text) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        try (var consumer = new KafkaConsumer<>(Map.<String, Object>of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, UUID.randomUUID().toString(), ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"), new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor("executions.DLT").stream().map(info -> new TopicPartition(info.topic(), info.partition())).toList();
            consumer.assign(partitions);
            var ends = consumer.endOffsets(partitions);
            while (partitions.stream().anyMatch(partition -> consumer.position(partition) < ends.get(partition)))
                for (var message : consumer.poll(Duration.ofMillis(200))) if ((message.key() + message.value()).contains(text)) found.add(message);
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
