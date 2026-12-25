package com.adeeshalytics.foms.repository;

import com.adeeshalytics.foms.domain.Order;
import com.adeeshalytics.foms.domain.OrderStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {
    // Responses include the instrument symbol after the session closes, so these reads fetch the instrument too.
    @Override @EntityGraph(attributePaths = "instrument") Optional<Order> findById(UUID id);
    @Override @EntityGraph(attributePaths = "instrument") Page<Order> findAll(Pageable pageable);
    @EntityGraph(attributePaths = "instrument") Optional<Order> findByClientIdAndClientOrderId(String clientId, String clientOrderId);

    /** Reads only the ID, so no Order enters the persistence context before the instrument is locked. */
    @Query("select o.instrument.id from Order o where o.id = :orderId")
    Optional<UUID> findInstrumentIdByOrderId(@Param("orderId") UUID orderId);

    @Query("select o from Order o join fetch o.instrument where o.instrument.id = :instrumentId and o.status in :statuses")
    List<Order> findActiveByInstrumentId(@Param("instrumentId") UUID instrumentId, @Param("statuses") Collection<OrderStatus> statuses);
    long countByInstrumentId(UUID instrumentId);
    long countByInstrumentIdAndStatusIn(UUID instrumentId, Collection<OrderStatus> statuses);
}
