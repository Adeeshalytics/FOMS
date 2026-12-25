package com.adeeshalytics.foms.outbox;

import com.adeeshalytics.foms.domain.Execution;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.io.UncheckedIOException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.*;

@Component
public class Outbox {
    private final EntityManager entities;
    private final ObjectMapper json;
    public Outbox(EntityManager entities, ObjectMapper json) { this.entities = entities; this.json = json; }

    /** MANDATORY: the event must share the execution's transaction, so that both are saved or neither is. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void add(Execution execution) {
        ExecutionEvent event = ExecutionEvent.from(execution);
        try {
            // persist, not save: save would first query for a row, because the ID is already set.
            entities.persist(new OutboxEvent(event.executionId(), event.symbol(), json.writeValueAsString(event)));
        } catch (JsonProcessingException exception) { throw new UncheckedIOException(exception); }
    }
}
