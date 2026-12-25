package com.adeeshalytics.foms.domain;

import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import static org.assertj.core.api.Assertions.assertThat;

class ExecutionTest {
    @Test
    void keepsOnlyThePrecisionThatPostgresqlStores() {
        var instrument = new Instrument("ACME", "Acme", AssetType.EQUITY, "USD", new BigDecimal("0.01"));
        var buy = new Order("buyer", "1", instrument, OrderSide.BUY, OrderType.LIMIT, 1, BigDecimal.TEN);
        var sell = new Order("seller", "1", instrument, OrderSide.SELL, OrderType.LIMIT, 1, BigDecimal.TEN);

        var execution = new Execution(buy, sell, 1, BigDecimal.TEN, Instant.parse("2026-01-01T00:00:00.123456789Z"));

        assertThat(execution.getExecutedAt()).isEqualTo(Instant.parse("2026-01-01T00:00:00.123456Z"));
    }
}
