package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.repository.ExecutionRepository;
import com.adeeshalytics.foms.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import java.math.BigDecimal;
import static org.assertj.core.api.Assertions.assertThat;

class OrderMatchingIntegrationTest extends PostgresIntegrationTest {
    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;
    @Autowired private ExecutionRepository executions;

    @Test
    void persistsAPartialExecutionAndBothOrderStatesAtomically() {
        instruments.create("MATCH", "Matching Test", AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        var restingId = orders.submit(new SubmitOrderCommand("seller", "ask-1", "MATCH", OrderSide.SELL, OrderType.LIMIT, 10, new BigDecimal("100.00"))).order().getId();
        var incomingId = orders.submit(new SubmitOrderCommand("buyer", "bid-1", "MATCH", OrderSide.BUY, OrderType.LIMIT, 4, new BigDecimal("101.00"))).order().getId();

        // Reload both: the object returned by the first submit is detached and never sees the later fill.
        var resting = orders.find(restingId);
        assertThat(orders.find(incomingId).getStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(resting.getStatus()).isEqualTo(OrderStatus.PARTIALLY_FILLED);
        assertThat(resting.remainingQuantity()).isEqualTo(6);
        assertThat(executions.findByBuyOrderIdOrSellOrderId(incomingId, restingId, Pageable.unpaged())).singleElement().satisfies(execution -> {
            assertThat(execution.getQuantity()).isEqualTo(4);
            assertThat(execution.getExecutionPrice()).isEqualByComparingTo("100.00");
        });
    }
}
