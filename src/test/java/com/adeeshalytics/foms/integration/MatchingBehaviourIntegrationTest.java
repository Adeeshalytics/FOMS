package com.adeeshalytics.foms.integration;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.repository.*;
import com.adeeshalytics.foms.service.*;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.assertThat;

/** Matching results that must not depend on how resting orders are fetched. Books are larger than one fetch of 100. */
class MatchingBehaviourIntegrationTest extends PostgresIntegrationTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired private InstrumentService instruments;
    @Autowired private OrderService orders;
    @Autowired private OrderRepository orderRepository;
    @Autowired private JdbcTemplate db;
    @Autowired private EntityManagerFactory entityManagerFactory;

    @Test
    void agreesWithMatchingTheWholeBookInMemory() {
        Random random = new Random(42);
        for (int round = 0; round < 40; round++) {
            Instrument instrument = newInstrument();
            List<Order> book = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                boolean bid = random.nextBoolean();
                int cents = 1 + random.nextInt(10);
                // About one resting order in 400 belongs to the incoming client, so some rounds stop at a self-trade.
                String client = random.nextInt(400) == 0 ? "incoming" : "maker-" + random.nextInt(20);
                book.add(resting(instrument, client, bid ? OrderSide.BUY : OrderSide.SELL, 1 + random.nextInt(5),
                        price(bid ? 10_000 - cents : 10_000 + cents), START.plusSeconds(random.nextInt(1_000_000))));
            }
            orderRepository.saveAll(book);

            OrderSide side = random.nextBoolean() ? OrderSide.BUY : OrderSide.SELL;
            boolean market = random.nextInt(4) == 0;
            int cents = random.nextInt(12);
            BigDecimal limit = market ? null : price(side == OrderSide.BUY ? 10_000 + cents : 10_000 - cents);
            long quantity = 1 + random.nextInt(600);
            var expected = new PriceTimeMatcher().match(new Order("incoming", "x", instrument, side, market ? OrderType.MARKET : OrderType.LIMIT, quantity, limit), book)
                    .stream().collect(Collectors.toMap(match -> match.restingOrder().getId(), MatchCandidate::quantity));

            UUID id = submit(instrument, side, market ? OrderType.MARKET : OrderType.LIMIT, quantity, limit);

            assertThat(fills(id)).as("round %d", round).isEqualTo(expected);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 100, 101, 102, 201})
    void stopsAtTheFirstOrderOfTheSameClient(int position) {
        Instrument instrument = newInstrument();
        List<Order> asks = asks(instrument, 250);
        asks.set(position - 1, resting(instrument, "incoming", OrderSide.SELL, 1, price(10_000 + position), START));
        orderRepository.saveAll(asks);

        UUID id = submit(instrument, OrderSide.BUY, OrderType.LIMIT, 250, price(20_000));

        assertThat(fills(id).keySet()).isEqualTo(ids(asks.subList(0, position - 1)));
        assertThat(orders.find(id).getStatus()).isEqualTo(position == 1 ? OrderStatus.ACCEPTED : OrderStatus.PARTIALLY_FILLED);
    }

    @ParameterizedTest
    @ValueSource(ints = {99, 100, 101, 200, 250})
    void takesExactlyTheBestOrders(int quantity) {
        Instrument instrument = newInstrument();
        List<Order> asks = asks(instrument, 250);
        orderRepository.saveAll(asks);

        UUID id = submit(instrument, OrderSide.BUY, OrderType.LIMIT, quantity, price(20_000));

        assertThat(fills(id).keySet()).isEqualTo(ids(asks.subList(0, quantity)));
        assertThat(orders.find(id).getStatus()).isEqualTo(OrderStatus.FILLED);
    }

    @ParameterizedTest
    @CsvSource({"BUY, SELL", "SELL, BUY"})
    void marketOrderTakesEverythingThenCancelsTheRest(OrderSide side, OrderSide restingSide) {
        Instrument instrument = newInstrument();
        List<Order> book = new ArrayList<>();
        for (int i = 0; i < 150; i++) book.add(resting(instrument, "maker", restingSide, 1, price(1 + i * 1_000), START.plusSeconds(i)));
        orderRepository.saveAll(book);

        UUID id = submit(instrument, side, OrderType.MARKET, 500, null);

        assertThat(fills(id).keySet()).isEqualTo(ids(book));
        assertThat(orders.find(id).getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(orders.find(id).getFilledQuantity()).isEqualTo(150);
    }

    @Test
    void amendingToACrossingPriceSweepsTheBook() {
        Instrument instrument = newInstrument();
        List<Order> asks = asks(instrument, 150);
        orderRepository.saveAll(asks);
        UUID id = submit(instrument, OrderSide.BUY, OrderType.LIMIT, 150, price(5_000));

        orders.amend(id, 150, price(20_000));

        assertThat(fills(id).keySet()).isEqualTo(ids(asks));
    }

    @Test
    void ordersWithTheSamePriceAndTimeFillInIdOrder() {
        Instrument instrument = newInstrument();
        for (int i = 0; i < 20; i++) orderRepository.save(resting(instrument, "maker", OrderSide.SELL, 1, price(10_000), START));
        List<UUID> byId = db.queryForList("select id from orders where instrument_id = ? order by id", UUID.class, instrument.getId());

        UUID id = submit(instrument, OrderSide.BUY, OrderType.LIMIT, 5, price(10_000));

        assertThat(fills(id).keySet()).isEqualTo(Set.copyOf(byId.subList(0, 5)));
    }

    @ParameterizedTest
    @CsvSource({"99.00, 0", "100.05, 5", "200.00, 100"}) // limit price, resting orders loaded
    void loadsOnlyMatchableOrdersInBatches(BigDecimal limit, int loaded) {
        Instrument instrument = newInstrument();
        List<Order> book = asks(instrument, 250);
        for (int i = 0; i < 250; i++) book.add(resting(instrument, "maker", OrderSide.BUY, 1, price(5_000 - i), START));
        orderRepository.saveAll(book);
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        try {
            submit(instrument, OrderSide.BUY, OrderType.LIMIT, 5, limit);
            assertThat(statistics.getEntityStatistics(Order.class.getName()).getLoadCount()).isEqualTo(loaded);
        } finally { statistics.setStatisticsEnabled(false); statistics.clear(); }
    }

    /** Asks of quantity 1 in priority order: each is one cent worse than the one before. */
    private static List<Order> asks(Instrument instrument, int count) {
        List<Order> asks = new ArrayList<>();
        for (int i = 1; i <= count; i++) asks.add(resting(instrument, "maker", OrderSide.SELL, 1, price(10_000 + i), START));
        return asks;
    }

    private static Order resting(Instrument instrument, String client, OrderSide side, long quantity, BigDecimal price, Instant acceptedAt) {
        Order order = new Order(client, UUID.randomUUID().toString(), instrument, side, OrderType.LIMIT, quantity, price);
        order.accept(acceptedAt);
        return order;
    }

    private Instrument newInstrument() {
        String symbol = "B" + UUID.randomUUID().toString().substring(0, 13).toUpperCase(Locale.ROOT);
        return instruments.create(symbol, symbol, AssetType.EQUITY, "USD", new BigDecimal("0.01"));
    }

    private UUID submit(Instrument instrument, OrderSide side, OrderType type, long quantity, BigDecimal price) {
        return orders.submit(new SubmitOrderCommand("incoming", UUID.randomUUID().toString(), instrument.getSymbol(), side, type, quantity, price)).order().getId();
    }

    /** Quantity filled against each resting order, by its ID. */
    private Map<UUID, Long> fills(UUID incoming) {
        Map<UUID, Long> fills = new HashMap<>();
        db.query("select case when buy_order_id = ? then sell_order_id else buy_order_id end as resting, quantity from executions where ? in (buy_order_id, sell_order_id)",
                row -> { fills.merge(row.getObject("resting", UUID.class), row.getLong("quantity"), Long::sum); }, incoming, incoming);
        return fills;
    }

    private static Set<UUID> ids(List<Order> orders) { return orders.stream().map(Order::getId).collect(Collectors.toSet()); }

    private static BigDecimal price(int cents) { return BigDecimal.valueOf(cents, 2); }
}
