package com.adeeshalytics.foms.service;

import com.adeeshalytics.foms.domain.*;
import com.adeeshalytics.foms.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.List;

@Service
public class OrderService {
    private final InstrumentRepository instruments;
    private final OrderRepository orders;
    private final ExecutionRepository executions;
    private final AuditEventRepository auditEvents;
    private final ApplicationEventPublisher events;
    private final PriceTimeMatcher matcher = new PriceTimeMatcher();

    public OrderService(InstrumentRepository instruments, OrderRepository orders, ExecutionRepository executions,
                        AuditEventRepository auditEvents, ApplicationEventPublisher events) {
        this.instruments = instruments; this.orders = orders; this.executions = executions; this.auditEvents = auditEvents; this.events = events;
    }

    /**
     * The instrument row lock is held until commit, so the next request for this instrument sees everything done here.
     * Identical submissions name the same symbol, so the same lock also makes the replay check safe.
     */
    @Transactional
    public OrderSubmission submit(SubmitOrderCommand command) {
        Instrument instrument = instruments.findBySymbolForUpdate(command.symbol()).orElseThrow(() -> new ResourceNotFoundException("instrument not found"));
        var existing = orders.findByClientIdAndClientOrderId(command.clientId(), command.clientOrderId());
        if (existing.isPresent()) {
            if (!sameSubmission(existing.get(), command)) throw new IllegalStateException("client order ID was previously used with different details");
            return new OrderSubmission(existing.get(), true);
        }
        if (!instrument.isActive()) throw new IllegalStateException("instrument is inactive");
        return new OrderSubmission(submitNew(command, instrument), false);
    }

    private Order submitNew(SubmitOrderCommand command, Instrument instrument) {
        Order incoming = new Order(command.clientId(), command.clientOrderId(), instrument, command.side(), command.orderType(), command.quantity(), command.limitPrice());
        incoming.accept(Instant.now());
        orders.save(incoming);
        auditEvents.save(new AuditEvent(incoming, "ACCEPTED", "{}"));
        matchIncoming(incoming, instrument);
        if (incoming.getOrderType() == OrderType.MARKET && incoming.remainingQuantity() > 0) {
            incoming.cancel();
            auditEvents.save(new AuditEvent(incoming, "CANCELLED", "{\"reason\":\"market IOC remainder\"}"));
        }
        events.publishEvent(new OrderBookRefreshRequested(instrument.getId()));
        return incoming;
    }

    private boolean sameSubmission(Order order, SubmitOrderCommand command) {
        return order.getInstrument().getSymbol().equals(command.symbol())
                && order.getSide() == command.side()
                && order.getOrderType() == command.orderType()
                && order.getOriginalQuantity() == command.quantity()
                && ((order.getLimitPrice() == null && command.limitPrice() == null)
                    || (order.getLimitPrice() != null && command.limitPrice() != null && order.getLimitPrice().compareTo(command.limitPrice()) == 0));
    }

    private void matchIncoming(Order incoming, Instrument instrument) {
        List<Order> resting = orders.findActiveByInstrumentId(instrument.getId(), List.of(OrderStatus.ACCEPTED, OrderStatus.PARTIALLY_FILLED));
        for (MatchCandidate match : matcher.match(incoming, resting)) {
            Order passive = match.restingOrder();
            incoming.applyFill(match.quantity(), match.executionPrice());
            passive.applyFill(match.quantity(), match.executionPrice());
            Order buy = incoming.getSide() == OrderSide.BUY ? incoming : passive;
            Order sell = incoming.getSide() == OrderSide.SELL ? incoming : passive;
            executions.save(new Execution(buy, sell, match.quantity(), match.executionPrice(), Instant.now()));
            auditEvents.save(new AuditEvent(incoming, incoming.getStatus() == OrderStatus.FILLED ? "FILLED" : "PARTIALLY_FILLED", "{}"));
            auditEvents.save(new AuditEvent(passive, passive.getStatus() == OrderStatus.FILLED ? "FILLED" : "PARTIALLY_FILLED", "{}"));
        }
    }

    @Transactional(readOnly = true)
    public Order find(java.util.UUID id) { return orders.findById(id).orElseThrow(() -> new ResourceNotFoundException("order not found")); }

    @Transactional(readOnly = true)
    public Order find(String clientId, String clientOrderId) { return orders.findByClientIdAndClientOrderId(clientId, clientOrderId).orElseThrow(() -> new ResourceNotFoundException("order not found")); }

    @Transactional(readOnly = true)
    public org.springframework.data.domain.Page<Order> list(org.springframework.data.domain.Pageable pageable) { return orders.findAll(pageable); }

    @Transactional
    public Order cancel(java.util.UUID orderId) {
        Order order = lockInstrumentThenLoad(orderId);
        order.cancel();
        auditEvents.save(new AuditEvent(order, "CANCELLED", "{}"));
        events.publishEvent(new OrderBookRefreshRequested(order.getInstrument().getId()));
        return order;
    }

    @Transactional
    public Order amend(java.util.UUID orderId, long quantity, java.math.BigDecimal price) {
        Order order = lockInstrumentThenLoad(orderId);
        order.amend(quantity, price, Instant.now());
        auditEvents.save(new AuditEvent(order, "AMENDED", "{}"));
        matchIncoming(order, order.getInstrument());
        events.publishEvent(new OrderBookRefreshRequested(order.getInstrument().getId()));
        return order;
    }

    /**
     * Loading the order before the lock would leave a stale copy in the persistence context, and Hibernate returns that
     * copy even if a later query reads newer data. An order never changes instrument, so its ID is safe to read first.
     */
    private Order lockInstrumentThenLoad(java.util.UUID orderId) {
        java.util.UUID instrumentId = orders.findInstrumentIdByOrderId(orderId).orElseThrow(() -> new ResourceNotFoundException("order not found"));
        instruments.findByIdForUpdate(instrumentId).orElseThrow(() -> new ResourceNotFoundException("instrument not found"));
        return find(orderId);
    }
}
