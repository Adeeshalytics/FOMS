package com.adeeshalytics.settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** The fields settlement needs from a FOMS execution message. Format: contracts/execution-event.json. */
record ExecutionEvent(int version, UUID executionId, String symbol, String currency, String buyClientId, String sellClientId,
                      long quantity, BigDecimal price, Instant executedAt) {
    static ExecutionEvent parse(ObjectMapper json, String message) {
        ExecutionEvent event;
        try { event = json.readValue(message, ExecutionEvent.class); }
        catch (JsonProcessingException exception) { throw new InvalidEventException("not a readable execution event", exception); }
        if (event == null) throw new InvalidEventException("empty event", null);
        if (event.version != 1) throw new InvalidEventException("unsupported version " + event.version, null);
        if (event.executionId == null || event.symbol == null || event.currency == null || event.buyClientId == null || event.sellClientId == null || event.executedAt == null)
            throw new InvalidEventException("a required field is missing", null);
        if (event.quantity <= 0 || event.price == null || event.price.signum() <= 0 || event.price.scale() > 8)
            throw new InvalidEventException("invalid quantity or price", null);
        return event;
    }
}
