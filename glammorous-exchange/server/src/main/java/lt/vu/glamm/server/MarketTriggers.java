package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class MarketTriggers {
    private final JdbcClient jdbc;
    private final OrderService orders;

    MarketTriggers(JdbcClient jdbc, OrderService orders) {
        this.jdbc = jdbc;
        this.orders = orders;
    }

    @Transactional
    Stop createStop(UUID owner, UUID instrument, String side, BigDecimal quantity, BigDecimal trigger,
                    BigDecimal limit, int days, String key) {
        lock();
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO stop_orders (id, account_id, instrument_id, side, quantity, trigger_price,
                    limit_price, days, after_trade_id, expires_at, idempotency_key)
                SELECT :id, :owner, i.id, :side, :quantity, :trigger, :limit, :days,
                    COALESCE((SELECT max(id) FROM trades WHERE instrument_id = i.id), 0),
                    CURRENT_TIMESTAMP + make_interval(days => :days), :key
                FROM instruments i WHERE i.id = :instrument
                ON CONFLICT (account_id, idempotency_key) DO NOTHING
                """).param("id", id).param("owner", owner).param("side", side).param("quantity", quantity)
                .param("trigger", trigger).param("limit", limit).param("days", days)
                .param("instrument", instrument).param("key", key).update();
        if (inserted == 1) {
            return stopById(owner, id);
        }
        if (key == null) {
            return null;
        }
        var previous = jdbc.sql("""
                SELECT id FROM stop_orders WHERE account_id = ? AND idempotency_key = ?
                """).params(owner, key).query(UUID.class).optional().orElse(null);
        return previous == null ? null : stopById(owner, previous);
    }

    List<Stop> stops(UUID account) {
        return jdbc.sql("""
                SELECT s.*, i.symbol, i.currency FROM stop_orders s JOIN instruments i ON i.id = s.instrument_id
                WHERE s.account_id = ? ORDER BY s.created_at DESC, s.id DESC LIMIT 100
                """).param(account).query((row, index) -> stop(row)).list();
    }

    private Stop stopById(UUID owner, UUID id) {
        return jdbc.sql("""
                SELECT s.*, i.symbol, i.currency FROM stop_orders s JOIN instruments i ON i.id = s.instrument_id
                WHERE s.id = ? AND s.account_id = ?
                """).params(id, owner).query((row, index) -> stop(row)).single();
    }

    private static Stop stop(java.sql.ResultSet row) throws java.sql.SQLException {
        return new Stop(row.getObject("id", UUID.class), row.getObject("instrument_id", UUID.class),
                row.getString("symbol"), row.getString("currency"), row.getString("side"), row.getBigDecimal("quantity").stripTrailingZeros(),
                decimal(row.getBigDecimal("trigger_price")), decimal(row.getBigDecimal("limit_price")),
                row.getInt("days"), row.getString("status"), row.getObject("expires_at", OffsetDateTime.class),
                row.getObject("result_order_id", UUID.class), row.getString("failure_code"));
    }

    @Transactional
    boolean cancelStop(UUID owner, UUID id) {
        lock();
        return jdbc.sql("""
                UPDATE stop_orders SET status = 'CANCELLED'
                WHERE id = ? AND account_id = ? AND status IN ('WAITING', 'CANCELLED')
                """).params(id, owner).update() == 1;
    }

    UUID createAlert(UUID owner, UUID instrument, String direction, BigDecimal target) {
        var id = UUID.randomUUID();
        int created = jdbc.sql("""
                INSERT INTO price_alerts (id, account_id, instrument_id, direction, target_price, after_trade_id)
                SELECT :id, :owner, i.id, :direction, :target,
                    COALESCE((SELECT max(id) FROM trades WHERE instrument_id = i.id), 0)
                FROM instruments i WHERE i.id = :instrument
                """).param("id", id).param("owner", owner).param("instrument", instrument)
                .param("direction", direction).param("target", target).update();
        return created == 1 ? id : null;
    }

    List<Alert> alerts(UUID owner) {
        return jdbc.sql("""
                SELECT a.id, i.symbol, i.currency, a.direction, a.target_price, a.cancelled,
                       t.price, t.executed_at
                FROM price_alerts a JOIN instruments i ON i.id = a.instrument_id
                LEFT JOIN trades t ON t.id = a.triggered_trade_id
                WHERE a.account_id = ? ORDER BY a.created_at DESC, a.id DESC LIMIT 100
                """).param(owner).query((row, index) -> new Alert(row.getObject("id", UUID.class),
                        row.getString("symbol"), row.getString("currency"), row.getString("direction"),
                        decimal(row.getBigDecimal("target_price")), row.getBoolean("cancelled"),
                        decimal(row.getBigDecimal("price")), row.getObject("executed_at", OffsetDateTime.class))).list();
    }

    boolean cancelAlert(UUID owner, UUID id) {
        return jdbc.sql("""
                UPDATE price_alerts SET cancelled = TRUE
                WHERE id = ? AND account_id = ? AND triggered_trade_id IS NULL
                """).params(id, owner).update() == 1;
    }

    @Scheduled(fixedDelay = 1000)
    @Transactional
    void applyTriggers() {
        lock();
        jdbc.sql("""
                UPDATE stop_orders SET status = 'EXPIRED' WHERE status = 'WAITING' AND expires_at <= CURRENT_TIMESTAMP
                """).update();
        var due = jdbc.sql("""
                SELECT s.id, s.account_id, a.account_type, s.instrument_id, s.side, s.quantity, s.limit_price, s.expires_at
                FROM stop_orders s JOIN accounts a ON a.id = s.account_id
                WHERE s.status = 'WAITING' AND EXISTS (
                    SELECT 1 FROM trades t WHERE t.instrument_id = s.instrument_id
                      AND t.id > s.after_trade_id AND t.executed_at < s.expires_at
                      AND ((s.side = 'BUY' AND t.price >= s.trigger_price) OR (s.side = 'SELL' AND t.price <= s.trigger_price))
                )
                ORDER BY s.created_at, s.id LIMIT 30
                """).query((row, index) -> new Due(row.getObject("id", UUID.class),
                        new AuthController.Account(row.getObject("account_id", UUID.class),
                                AuthController.AccountType.valueOf(row.getString("account_type"))),
                        row.getObject("instrument_id", UUID.class), OrderController.Side.valueOf(row.getString("side")),
                        row.getBigDecimal("quantity").stripTrailingZeros(), row.getBigDecimal("limit_price"), row.getObject("expires_at", OffsetDateTime.class)))
                .list();
        for (var item : due) {
            var limit = new OrderController.Submission(item.instrument(), item.side(), OrderController.Type.LIMIT,
                    item.quantity(), decimal(item.price()), 90, null, null);
            var outcome = orders.submit(item.owner(), limit, item.price(), null);
            if (outcome.id() != null) {
                jdbc.sql("UPDATE exchange_orders SET expires_at = ? WHERE id = ?").params(item.expires(), outcome.id()).update();
            }
            jdbc.sql("""
                    UPDATE stop_orders SET status = :status, result_order_id = :order, failure_code = :failure WHERE id = :id
                    """).param("status", outcome.error() == null ? "TRIGGERED" : "REJECTED")
                    .param("order", outcome.id()).param("failure", outcome.error()).param("id", item.id()).update();
        }

        jdbc.sql("""
                UPDATE price_alerts a SET triggered_trade_id = candidate.trade
                FROM (
                    SELECT p.id, matching.id AS trade
                    FROM price_alerts p JOIN LATERAL (
                        SELECT t.id FROM trades t WHERE t.instrument_id = p.instrument_id AND t.id > p.after_trade_id
                        AND ((p.direction = 'ABOVE' AND t.price >= p.target_price)
                          OR (p.direction = 'BELOW' AND t.price <= p.target_price))
                        ORDER BY t.id LIMIT 1
                    ) matching ON TRUE
                    WHERE p.triggered_trade_id IS NULL AND NOT p.cancelled
                    ORDER BY p.created_at, p.id LIMIT 100
                ) candidate
                WHERE a.id = candidate.id AND a.triggered_trade_id IS NULL AND NOT a.cancelled
                """).update();
    }

    private void lock() {
        orders.lockMatching();
    }

    private static String decimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    record Stop(UUID id, UUID instrumentId, String symbol, String currency, String side, BigDecimal quantity,
                String triggerPrice, String limitPrice, int expirationDays, String status, OffsetDateTime expiresAt,
                UUID resultOrderId, String failureCode) {}
    record Alert(UUID id, String symbol, String currency, String direction, String targetPrice, boolean cancelled,
                 String triggeredPrice, OffsetDateTime triggeredAt) {}
    private record Due(UUID id, AuthController.Account owner, UUID instrument, OrderController.Side side, BigDecimal quantity,
                       BigDecimal price, OffsetDateTime expires) {}
}

