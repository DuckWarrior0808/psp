package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class OrderService {
    private final JdbcClient jdbc;

    OrderService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    SubmitResult submit(AuthController.Account account, OrderController.Submission request, BigDecimal price, String key) {
        UUID owner = account.id();
        UUID instrumentId = request.instrumentId();
        var side = request.side();
        long quantity = request.quantity();
        boolean market = request.type() == OrderController.Type.MARKET;
        lockMatching();
        lockAccount(owner);
        if (key != null) {
            var previous = jdbc.sql("""
                    SELECT id, instrument_id, side, order_type, quantity, limit_price, initial_filled_quantity
                    FROM exchange_orders WHERE trader_id = ? AND idempotency_key = ?
                    """).params(owner, key).query((row, index) -> new Previous(
                            row.getObject("id", UUID.class), row.getObject("instrument_id", UUID.class),
                            row.getString("side"), row.getString("order_type"), row.getLong("quantity"), row.getBigDecimal("limit_price"), row.getLong("initial_filled_quantity")))
                    .optional().orElse(null);
            if (previous != null) {
                boolean same = previous.instrumentId().equals(instrumentId) && previous.side().equals(side.name())
                        && previous.quantity() == quantity && previous.type().equals(request.type().name())
                        && (market || previous.price().compareTo(price) == 0);
                return same ? new SubmitResult(previous.id(), previous.filled(), submissionStatus(previous.filled(), quantity, market), null) : new SubmitResult(null, 0, null, "IDEMPOTENCY_CONFLICT");
            }
        }

        var instrument = jdbc.sql("SELECT issuer_id, currency FROM instruments WHERE id = ? FOR UPDATE")
                .param(instrumentId).query((row, index) ->
                        new Instrument(row.getObject("issuer_id", UUID.class), row.getString("currency")))
                .optional().orElse(null);
        if (instrument == null) {
            return new SubmitResult(null, 0, null, "INSTRUMENT_NOT_FOUND");
        }
        boolean buy = side == OrderController.Side.BUY;
        if (account.accountType() == AuthController.AccountType.COMPANY
                && (buy || !instrument.issuer().equals(owner))) {
            return new SubmitResult(null, 0, null, "ISSUER_SELL_ONLY");
        }

        if (!buy && moveShares(owner, instrumentId, quantity) == 0) {
            return new SubmitResult(null, 0, null, "INSUFFICIENT_SHARES");
        }
        if (buy && !market && moveCash(owner, instrument.currency(), price.multiply(BigDecimal.valueOf(quantity))) == 0) {
            return new SubmitResult(null, 0, null, "INSUFFICIENT_FUNDS");
        }

        var id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO exchange_orders (id, instrument_id, trader_id, side, order_type, quantity, limit_price,
                    status, idempotency_key, reservation_managed)
                VALUES (:id, :instrument, :owner, :side, :type, :quantity, :price, :status, :key, TRUE)
                """).param("id", id).param("instrument", instrumentId).param("owner", owner)
                .param("side", side.name()).param("type", request.type().name()).param("quantity", quantity)
                .param("price", price).param("status", submissionStatus(0, quantity, market)).param("key", key).update();
        long filled = match(id, owner, instrumentId, instrument.currency(), buy, quantity, price);
        if (market && !buy && filled < quantity) {
            moveShares(owner, instrumentId, filled - quantity);
        }
        if (filled > 0) {
            jdbc.sql("UPDATE exchange_orders SET initial_filled_quantity = ? WHERE id = ?").params(filled, id).update();
        }
        return new SubmitResult(id, filled, submissionStatus(filled, quantity, market), null);
    }

    @Transactional
    String cancel(UUID owner, UUID id) {
        lockMatching();
        lockAccount(owner);
        var order = jdbc.sql("""
                SELECT o.instrument_id, o.side, o.quantity - o.filled_quantity AS remaining,
                       o.limit_price, o.status, o.reservation_managed, i.currency
                FROM exchange_orders o JOIN instruments i ON i.id = o.instrument_id
                WHERE o.id = ? AND o.trader_id = ?
                FOR UPDATE OF i, o
                """).params(id, owner).query((row, index) -> new Cancellation(
                        row.getObject("instrument_id", UUID.class), row.getString("side"), row.getLong("remaining"),
                        row.getBigDecimal("limit_price"), row.getString("status"), row.getBoolean("reservation_managed"),
                        row.getString("currency"))).optional().orElse(null);
        if (order == null) {
            return "ORDER_NOT_FOUND";
        }
        if ("CANCELLED".equals(order.status())) {
            return null;
        }
        if (!"OPEN".equals(order.status()) || !order.managed()) {
            return "ORDER_NOT_CANCELLABLE";
        }

        int released = "BUY".equals(order.side())
                ? moveCash(owner, order.currency(), order.price().multiply(BigDecimal.valueOf(-order.remaining())))
                : moveShares(owner, order.instrumentId(), -order.remaining());
        if (released != 1) {
            throw new IllegalStateException("Order reservation is inconsistent");
        }
        jdbc.sql("UPDATE exchange_orders SET status = 'CANCELLED' WHERE id = ?").param(id).update();
        return null;
    }

    OrderPage list(UUID account, int limit, Long cursor) {
        var orders = jdbc.sql("""
                SELECT o.id, o.priority, o.instrument_id, i.symbol, i.currency, o.side, o.order_type,
                       o.quantity, o.filled_quantity, o.limit_price, o.status
                FROM exchange_orders o JOIN instruments i ON i.id = o.instrument_id
                WHERE o.trader_id = :account AND (CAST(:cursor AS BIGINT) IS NULL OR o.priority < :cursor)
                ORDER BY o.priority DESC LIMIT :limit
                """).param("account", account).param("cursor", cursor).param("limit", limit + 1)
                .query((row, index) -> {
                    var price = row.getBigDecimal("limit_price");
                    var item = new OrderSummary(row.getObject("id", UUID.class), row.getObject("instrument_id", UUID.class),
                            row.getString("symbol"), row.getString("currency"), row.getString("side"), row.getString("order_type"),
                            row.getLong("quantity"), row.getLong("filled_quantity"),
                            price == null ? null : price.stripTrailingZeros().toPlainString(), row.getString("status"));
                    return new OrderRow(row.getLong("priority"), item);
                }).list();
        String next = orders.size() > limit ? Long.toString(orders.get(limit - 1).priority()) : null;
        return new OrderPage(orders.stream().limit(limit).map(OrderRow::summary).toList(), next);
    }

    record OrderSummary(UUID id, UUID instrumentId, String symbol, String currency, String side, String type,
                        long quantity, long filledQuantity, String price, String status) {}
    record OrderPage(List<OrderSummary> items, String nextCursor) {}
    private record OrderRow(long priority, OrderSummary summary) {}

    private void lockMatching() {
        // Settlement updates balances shared across instruments. Serialize order writes while those balances are moved.
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(173521, 1)").query(Integer.class).single();
    }

    private long match(UUID orderId, UUID owner, UUID instrument, String currency, boolean buy,
                       long quantity, BigDecimal limit) {
        String makerSelection = buy
                ? "side = 'SELL' AND (CAST(:limit AS NUMERIC) IS NULL OR limit_price <= :limit) ORDER BY limit_price ASC, priority"
                : "side = 'BUY' AND (CAST(:limit AS NUMERIC) IS NULL OR limit_price >= :limit) ORDER BY limit_price DESC, priority";
        boolean marketBuy = buy && limit == null;
        BigDecimal budget = marketBuy ? jdbc.sql("""
                SELECT available FROM cash_balances WHERE account_id = ? AND currency = ? FOR UPDATE
                """).params(owner, currency).query(BigDecimal.class).optional().orElse(BigDecimal.ZERO) : null;
        long remaining = quantity;
        while (remaining > 0) {
            var maker = jdbc.sql("""
                    SELECT id, trader_id, quantity - filled_quantity AS remaining, limit_price
                    FROM exchange_orders
                    WHERE instrument_id = :instrument AND trader_id <> :owner
                      AND status = 'OPEN' AND reservation_managed AND
                    """ + makerSelection + " LIMIT 1")
                    .param("instrument", instrument).param("owner", owner).param("limit", limit)
                    .query((row, index) -> new Maker(row.getObject("id", UUID.class),
                            row.getObject("trader_id", UUID.class), row.getLong("remaining"), row.getBigDecimal("limit_price")))
                    .optional().orElse(null);
            if (maker == null) {
                break;
            }

            long fill = Math.min(remaining, maker.remaining());
            if (marketBuy) {
                fill = budget.divideToIntegralValue(maker.price()).min(BigDecimal.valueOf(fill)).longValueExact();
                if (fill == 0) {
                    break;
                }
                BigDecimal cost = maker.price().multiply(BigDecimal.valueOf(fill));
                if (moveCash(owner, currency, cost) != 1) {
                    throw new IllegalStateException("Market buy balance changed during settlement");
                }
                budget = budget.subtract(cost);
            }
            UUID buyer = buy ? owner : maker.owner();
            UUID seller = buy ? maker.owner() : owner;
            BigDecimal bid = buy && limit != null ? limit : maker.price();
            settle(instrument, currency, buyer, seller, fill, bid, maker.price());
            jdbc.sql("""
                    INSERT INTO trades (instrument_id, buy_order_id, sell_order_id, price, quantity)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(instrument, buy ? orderId : maker.id(), buy ? maker.id() : orderId, maker.price(), fill)
                    .update();
            jdbc.sql("""
                    UPDATE exchange_orders
                    SET filled_quantity = filled_quantity + :fill,
                        status = CASE WHEN filled_quantity + :fill = quantity THEN 'FILLED'
                                      WHEN order_type = 'MARKET' THEN 'CANCELLED' ELSE 'OPEN' END
                    WHERE id IN (:maker, :taker)
                    """).param("fill", fill).param("maker", maker.id()).param("taker", orderId).update();
            remaining -= fill;
        }
        return quantity - remaining;
    }

    private static String submissionStatus(long filled, long quantity, boolean market) {
        if (filled == quantity) {
            return "FILLED";
        }
        return market ? "CANCELLED" : "OPEN";
    }

    private void settle(UUID instrument, String currency, UUID buyer, UUID seller, long fill,
                        BigDecimal bid, BigDecimal executionPrice) {
        BigDecimal reserved = bid.multiply(BigDecimal.valueOf(fill));
        BigDecimal proceeds = executionPrice.multiply(BigDecimal.valueOf(fill));
        int buyerUpdated = jdbc.sql("""
                UPDATE cash_balances SET reserved = reserved - :reserved, available = available + :refund
                WHERE account_id = :buyer AND currency = :currency AND reserved >= :reserved
                """).param("reserved", reserved).param("refund", reserved.subtract(proceeds))
                .param("buyer", buyer).param("currency", currency).update();
        int sellerUpdated = jdbc.sql("""
                UPDATE share_balances SET reserved = reserved - :fill
                WHERE account_id = :seller AND instrument_id = :instrument AND reserved >= :fill
                """).param("fill", fill).param("seller", seller).param("instrument", instrument).update();
        if (buyerUpdated != 1 || sellerUpdated != 1) {
            throw new IllegalStateException("Trade reservation is inconsistent");
        }
        jdbc.sql("""
                INSERT INTO cash_balances (account_id, currency, available) VALUES (?, ?, ?)
                ON CONFLICT (account_id, currency)
                DO UPDATE SET available = cash_balances.available + EXCLUDED.available
                """).params(seller, currency, proceeds).update();
        jdbc.sql("""
                INSERT INTO share_balances (account_id, instrument_id, available) VALUES (?, ?, ?)
                ON CONFLICT (account_id, instrument_id)
                DO UPDATE SET available = share_balances.available + EXCLUDED.available
                """).params(buyer, instrument, fill).update();
    }


    private void lockAccount(UUID owner) {
        jdbc.sql("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE").param(owner).query(UUID.class).single();
    }

    private int moveCash(UUID owner, String currency, BigDecimal amount) {
        return jdbc.sql("""
                UPDATE cash_balances SET available = available - :delta, reserved = reserved + :delta
                WHERE account_id = :owner AND currency = :currency
                  AND available >= :delta AND reserved >= -:delta
                """).param("delta", amount).param("owner", owner).param("currency", currency).update();
    }

    private int moveShares(UUID owner, UUID instrument, long quantity) {
        return jdbc.sql("""
                UPDATE share_balances SET available = available - :delta, reserved = reserved + :delta
                WHERE account_id = :owner AND instrument_id = :instrument
                  AND available >= :delta AND reserved >= -:delta
                """).param("delta", quantity).param("owner", owner).param("instrument", instrument).update();
    }

    record SubmitResult(UUID id, long filled, String status, String error) {}
    private record Instrument(UUID issuer, String currency) {}
    private record Previous(UUID id, UUID instrumentId, String side, String type, long quantity, BigDecimal price, long filled) {}
    private record Maker(UUID id, UUID owner, long remaining, BigDecimal price) {}
    private record Cancellation(UUID instrumentId, String side, long remaining, BigDecimal price,
                                String status, boolean managed, String currency) {}
}

