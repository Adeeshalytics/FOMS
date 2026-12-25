package com.adeeshalytics.foms.repository;

import com.adeeshalytics.foms.domain.Order;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    int MATCH_BATCH_SIZE = 100;

    // Responses include the instrument symbol after the session closes, so these reads fetch the instrument too.
    @Override @EntityGraph(attributePaths = "instrument") Optional<Order> findById(UUID id);
    @Override @EntityGraph(attributePaths = "instrument") Page<Order> findAll(Pageable pageable);
    @EntityGraph(attributePaths = "instrument") Optional<Order> findByClientIdAndClientOrderId(String clientId, String clientOrderId);

    /** Reads only the ID, so no Order enters the persistence context before the instrument is locked. */
    @Query("select o.instrument.id from Order o where o.id = :orderId")
    Optional<UUID> findInstrumentIdByOrderId(@Param("orderId") UUID orderId);

    /**
     * The best resting asks for a buy, in price-time order; the ID makes equal price and time repeatable.
     * The status values and limit are written into the query on purpose. As parameters they would be unknown to a reused
     * query plan, and PostgreSQL could then not use an index that covers only active orders.
     */
    @Query("select o from Order o where o.instrument.id = :instrumentId and o.side = SELL and o.status in (ACCEPTED, PARTIALLY_FILLED)"
            + " and o.limitPrice <= :maxPrice order by o.limitPrice, o.acceptedAt, o.id limit " + MATCH_BATCH_SIZE)
    List<Order> findBestAsks(@Param("instrumentId") UUID instrumentId, @Param("maxPrice") BigDecimal maxPrice);

    /** The best resting bids for a sell. See {@link #findBestAsks}. */
    @Query("select o from Order o where o.instrument.id = :instrumentId and o.side = BUY and o.status in (ACCEPTED, PARTIALLY_FILLED)"
            + " and o.limitPrice >= :minPrice order by o.limitPrice desc, o.acceptedAt, o.id limit " + MATCH_BATCH_SIZE)
    List<Order> findBestBids(@Param("instrumentId") UUID instrumentId, @Param("minPrice") BigDecimal minPrice);

    // These two also spell out the status values, so that they can use the index on active orders.
    @Query("select o from Order o where o.instrument.id = :instrumentId and o.status in (ACCEPTED, PARTIALLY_FILLED)")
    List<Order> findActiveByInstrumentId(@Param("instrumentId") UUID instrumentId);
    @Query("select count(o) from Order o where o.instrument.id = :instrumentId and o.status in (ACCEPTED, PARTIALLY_FILLED)")
    long countActiveByInstrumentId(@Param("instrumentId") UUID instrumentId);
    long countByInstrumentId(UUID instrumentId);
}
