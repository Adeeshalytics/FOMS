package com.adeeshalytics.foms.outbox;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Sends unpublished events to Kafka. Delivery is at-least-once: a crash after Kafka confirms but before the commit
 * sends the batch again, so consumers must ignore events they have already handled.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "foms.outbox.publish", matchIfMissing = true)
class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final String TOPIC = "executions";
    private static final int BATCH_SIZE = 500;
    /**
     * Marks the batch first and returns it, but nothing is visible to others until the commit, which happens only after
     * Kafka has confirmed every message. SKIP LOCKED lets several publishers work on different rows at the same time.
     * There is deliberately no "greater than the last ID" cursor: transactions commit out of order, so it would miss rows.
     */
    private static final String TAKE_BATCH = """
            WITH batch AS MATERIALIZED (
                SELECT execution_id FROM outbox_events WHERE published_at IS NULL ORDER BY created_at LIMIT ? FOR UPDATE SKIP LOCKED)
            UPDATE outbox_events o SET published_at = CURRENT_TIMESTAMP FROM batch WHERE o.execution_id = batch.execution_id
            RETURNING o.message_key, o.payload::text""";

    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final KafkaTemplate<String, String> kafka;

    OutboxPublisher(JdbcTemplate db, TransactionTemplate transaction, KafkaTemplate<String, String> kafka) {
        this.db = db; this.transaction = transaction; this.kafka = kafka;
    }

    @Scheduled(fixedDelayString = "${foms.outbox.poll-interval:200ms}")
    void publish() {
        try {
            while (transaction.execute(status -> publishBatch()) == BATCH_SIZE) { }
        } catch (RuntimeException exception) {
            log.warn("Could not publish events; they stay in the outbox and will be sent again: {}", NestedExceptionUtils.getMostSpecificCause(exception).toString());
        }
    }

    private int publishBatch() {
        record Message(String key, String payload) { }
        List<Message> batch = db.query(TAKE_BATCH, (row, number) -> new Message(row.getString(1), row.getString(2)), BATCH_SIZE);
        var sends = batch.stream().map(message -> kafka.send(TOPIC, message.key(), message.payload())).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(sends).join(); // throws if any send failed, which rolls the whole batch back
        return batch.size();
    }
}
