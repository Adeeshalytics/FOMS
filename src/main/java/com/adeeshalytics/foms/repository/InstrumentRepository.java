package com.adeeshalytics.foms.repository;

import com.adeeshalytics.foms.domain.Instrument;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;
import java.util.UUID;

public interface InstrumentRepository extends JpaRepository<Instrument, UUID> {
    Optional<Instrument> findBySymbol(String symbol);
    boolean existsBySymbol(String symbol);

    /** Row lock held until the transaction ends. Everything that changes an instrument's orders must take it first. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Instrument i where i.symbol = :symbol")
    Optional<Instrument> findBySymbolForUpdate(@Param("symbol") String symbol);

    /** Same lock as {@link #findBySymbolForUpdate}, for callers that start from an order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from Instrument i where i.id = :id")
    Optional<Instrument> findByIdForUpdate(@Param("id") UUID id);
}
