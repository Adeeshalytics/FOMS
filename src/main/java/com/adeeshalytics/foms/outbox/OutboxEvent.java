package com.adeeshalytics.foms.outbox;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import java.time.Instant;
import java.util.UUID;

/** Uses the execution ID as its own ID, so an execution cannot have two events. */
@Entity
@Table(name = "outbox_events")
class OutboxEvent {
    @Id @Column(name = "execution_id") private UUID executionId;
    @Column(name = "message_key", nullable = false, length = 32) private String messageKey;
    @JdbcTypeCode(SqlTypes.JSON) @Column(nullable = false, columnDefinition = "jsonb") private String payload;
    @Column(name = "created_at", nullable = false) private Instant createdAt;

    protected OutboxEvent() { }
    OutboxEvent(UUID executionId, String messageKey, String payload) {
        this.executionId = executionId; this.messageKey = messageKey; this.payload = payload; this.createdAt = Instant.now();
    }
}
