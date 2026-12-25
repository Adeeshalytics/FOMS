package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.FomsApplication;
import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.Environment;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Runs a second copy of the application on the same database. Locks inside one JVM cannot pass this test. */
class MultipleInstancesIntegrationTest extends PostgresIntegrationTest {
    @Autowired private Environment environment;
    @Autowired private InstrumentService instruments;
    @Autowired private OrderService firstInstance;

    @Test
    void crossingOrdersSentToDifferentInstancesAlwaysMatch() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (var second = new SpringApplicationBuilder(FomsApplication.class).run("--server.port=0",
                "--spring.datasource.url=" + environment.getProperty("spring.datasource.url"),
                "--spring.datasource.username=" + environment.getProperty("spring.datasource.username"),
                "--spring.datasource.password=" + environment.getProperty("spring.datasource.password"))) {
            OrderService secondInstance = second.getBean(OrderService.class);
            for (int round = 0; round < 100; round++) {
                String symbol = "M" + round;
                instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
                var start = new CyclicBarrier(2);
                Future<UUID> buy = pool.submit(() -> { start.await(); return submit(firstInstance, symbol, OrderSide.BUY); });
                Future<UUID> sell = pool.submit(() -> { start.await(); return submit(secondInstance, symbol, OrderSide.SELL); });

                // Wait for both before reading either: whichever commits first rests until the other one fills it.
                UUID buyId = buy.get(30, TimeUnit.SECONDS), sellId = sell.get(30, TimeUnit.SECONDS);
                assertThat(firstInstance.find(buyId).getStatus()).as("round %d buy", round).isEqualTo(OrderStatus.FILLED);
                assertThat(firstInstance.find(sellId).getStatus()).as("round %d sell", round).isEqualTo(OrderStatus.FILLED);
            }
        } finally { pool.shutdownNow(); }
    }

    private static UUID submit(OrderService instance, String symbol, OrderSide side) {
        return instance.submit(new SubmitOrderCommand(side.name(), symbol, symbol, side, OrderType.LIMIT, 10, new BigDecimal("100"))).order().getId();
    }
}
