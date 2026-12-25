package com.adeeshalytics.settlement;

import org.slf4j.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.sql.Timestamp;

@Service
class SettlementService {
    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);
    private final JdbcTemplate db;
    SettlementService(JdbcTemplate db) { this.db = db; }

    /**
     * Records the settlement and its ledger entries together. If the execution was settled before, the insert adds no
     * row and nothing else happens. The primary key decides this, so it also holds for two consumers at the same moment.
     */
    @Transactional
    public void settle(ExecutionEvent event) {
        int inserted = db.update("""
                INSERT INTO settlements (execution_id, symbol, currency, buy_client_id, sell_client_id, quantity, price, executed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (execution_id) DO NOTHING""",
                event.executionId(), event.symbol(), event.currency(), event.buyClientId(), event.sellClientId(), event.quantity(), event.price(), Timestamp.from(event.executedAt()));
        if (inserted == 0) {
            log.info("Already settled, ignored: {}", event.executionId());
            return;
        }

        BigDecimal shares = BigDecimal.valueOf(event.quantity());
        BigDecimal cash = event.price().multiply(shares);
        enter(event, event.buyClientId(), "SECURITY", event.symbol(), shares);
        enter(event, event.buyClientId(), "CASH", event.currency(), cash.negate());
        enter(event, event.sellClientId(), "SECURITY", event.symbol(), shares.negate());
        enter(event, event.sellClientId(), "CASH", event.currency(), cash);
    }

    private void enter(ExecutionEvent event, String client, String assetType, String asset, BigDecimal amount) {
        db.update("INSERT INTO ledger_entries (execution_id, client_id, asset_type, asset, amount) VALUES (?, ?, ?, ?, ?)", event.executionId(), client, assetType, asset, amount);
    }
}
