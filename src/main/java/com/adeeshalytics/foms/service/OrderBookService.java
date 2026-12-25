package com.adeeshalytics.foms.service;

import com.adeeshalytics.foms.domain.Instrument;
import com.adeeshalytics.foms.domain.OrderStatus;
import com.adeeshalytics.foms.repository.OrderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;

/** Builds the book from committed orders on every read, so it is correct for any number of application instances. */
@Service
public class OrderBookService {
    private final InstrumentService instruments;
    private final OrderRepository orders;
    public OrderBookService(InstrumentService instruments, OrderRepository orders) { this.instruments = instruments; this.orders = orders; }
    @Transactional(readOnly = true)
    public OrderBookSnapshot get(String symbol) {
        Instrument instrument = instruments.findBySymbol(symbol);
        return OrderBookSnapshot.from(orders.findActiveByInstrumentId(instrument.getId(), List.of(OrderStatus.ACCEPTED, OrderStatus.PARTIALLY_FILLED)));
    }
}
