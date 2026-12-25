package com.adeeshalytics.foms.repository;

import com.adeeshalytics.foms.domain.Execution;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

public interface ExecutionRepository extends JpaRepository<Execution, UUID> {
    // Responses include the instrument symbol after the session closes, so these reads fetch the instrument too.
    @Override @EntityGraph(attributePaths = "instrument") Optional<Execution> findById(UUID id);
    @Override @EntityGraph(attributePaths = "instrument") Page<Execution> findAll(Pageable pageable);
    @EntityGraph(attributePaths = "instrument") Page<Execution> findByBuyOrderIdOrSellOrderId(UUID buyOrderId, UUID sellOrderId, Pageable pageable);
    long countByInstrumentId(UUID instrumentId);
}
