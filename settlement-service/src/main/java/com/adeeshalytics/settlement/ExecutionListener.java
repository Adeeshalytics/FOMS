package com.adeeshalytics.settlement;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka's position is saved only after settle has committed. A crash in between delivers the message again, which
 * settle ignores.
 */
@Component
class ExecutionListener {
    private final SettlementService settlements;
    private final ObjectMapper json;
    ExecutionListener(SettlementService settlements, ObjectMapper json) { this.settlements = settlements; this.json = json; }

    @KafkaListener(topics = "executions", concurrency = "3")
    void onExecution(String message) { settlements.settle(ExecutionEvent.parse(json, message)); }
}
