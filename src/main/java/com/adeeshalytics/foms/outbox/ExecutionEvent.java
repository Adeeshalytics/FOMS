package com.adeeshalytics.foms.outbox;

import com.adeeshalytics.foms.domain.Execution;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

/**
 * The message other services receive. contracts/execution-event.json is an example that both sides test against.
 * The price is text so that no JSON reader turns it into a floating-point number.
 */
record ExecutionEvent(int version, UUID executionId, String symbol, String currency, UUID buyOrderId, UUID sellOrderId,
                      String buyClientId, String sellClientId, long quantity, String price, Instant executedAt) {
    static ExecutionEvent from(Execution execution) {
        var instrument = execution.getInstrument();
        var buy = execution.getBuyOrder();
        var sell = execution.getSellOrder();
        // Always 8 decimals, as PostgreSQL stores it.
        return new ExecutionEvent(1, execution.getId(), instrument.getSymbol(), instrument.getCurrency(), buy.getId(), sell.getId(),
                buy.getClientId(), sell.getClientId(), execution.getQuantity(),
                execution.getExecutionPrice().setScale(8, RoundingMode.UNNECESSARY).toPlainString(),
                execution.getExecutedAt());
    }
}
