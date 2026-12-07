package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Objects;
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
    private final CurrencyService currencies;

    OrderService(JdbcClient jdbc, CurrencyService currencies) {
        this.jdbc = jdbc;
        this.currencies = currencies;
    }

    @Transactional
    SubmitResult submit(AuthController.Account account, OrderController.Submission request, BigDecimal price, String key) {
        UUID owner = account.id();
        UUID instrumentId = request.instrumentId();
        var side = request.side();
        long quantity = request.quantity();
        boolean market = request.type() == OrderController.Type.MARKET;
        Integer expiryDays = market ? null : Objects.requireNonNullElse(request.expirationDays(), 90);
        lockMatching();
        lockAccount(owner);
        if (key != null) {
            var previous = jdbc.sql("""
                    SELECT id, instrument_id, side, order_type, quantity, limit_price, initial_filled_quantity, expiry_days
                    FROM exchange_orders WHERE trader_id = ? AND idempotency_key = ?
                    """).params(owner, key).query((row, index) -> new Previous(
                            row.getObject("id", UUID.class), row.getObject("instrument_id", UUID.class),
                            row.getString("side"), row.getString("order_type"), row.getLong("quantity"), row.getBigDecimal("limit_price"), row.getLong("initial_filled_quantity"), row.getObject("expiry_days", Integer.class)))
                    .optional().orElse(null);
            if (previous != null) {
                boolean same = previous.instrumentId().equals(instrumentId) && previous.side().equals(side.name())
                        && previous.quantity() == quantity && previous.type().equals(request.type().name())
                        && Objects.equals(previous.expiryDays(), expiryDays)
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

        BigDecimal conversionRate = currencies.rate(CurrencyService.other(instrument.currency()), instrument.currency());
        if (market) {
            var quote = quote(owner, request, instrument.currency(), conversionRate);
            boolean partial = quote.filledQuantity() > 0 && quote.filledQuantity() < quantity;
            if (partial || request.confirmedQuantity() != null) {
                boolean confirmed = Objects.equals(request.confirmedQuantity(), quote.filledQuantity())
                        && request.confirmedTotal() != null
                        && new BigDecimal(quote.total()).compareTo(new BigDecimal(request.confirmedTotal())) == 0;
                if (!confirmed) {
                    return new SubmitResult(null, 0, null, "MARKET_CONFIRMATION_REQUIRED");
                }
            }
            if (buy && !currencies.fund(owner, instrument.currency(), new BigDecimal(quote.total()), conversionRate)) {
                return new SubmitResult(null, 0, null, "INSUFFICIENT_FUNDS");
            }
        }
        if (!buy && moveShares(owner, instrumentId, quantity) == 0) {
            return new SubmitResult(null, 0, null, "INSUFFICIENT_SHARES");
        }
        if (buy && !market) {
            var required = price.multiply(BigDecimal.valueOf(quantity));
            if (!currencies.fund(owner, instrument.currency(), required, conversionRate)) {
                return new SubmitResult(null, 0, null, "INSUFFICIENT_FUNDS");
            }
            if (moveCash(owner, instrument.currency(), required) != 1) {
                throw new IllegalStateException("Could not reserve funded cash");
            }
        }

        var id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO exchange_orders (id, instrument_id, trader_id, side, order_type, quantity, limit_price,
                    status, idempotency_key, reservation_managed, expiry_days, expires_at)
                VALUES (:id, :instrument, :owner, :side, :type, :quantity, :price, :status, :key, TRUE, :days,
                        CURRENT_TIMESTAMP + make_interval(days => CAST(:days AS INTEGER)))
                """).param("id", id).param("instrument", instrumentId).param("owner", owner)
                .param("side", side.name()).param("type", request.type().name()).param("quantity", quantity)
                .param("price", price).param("status", submissionStatus(0, quantity, market)).param("key", key).param("days", expiryDays).update();
        long filled = match(id, owner, instrumentId, instrument.currency(), buy, quantity, price);
        if (market && !buy && filled < quantity) {
            moveShares(owner, instrumentId, filled - quantity);
        }
        if (filled > 0) {
            jdbc.sql("UPDATE exchange_orders SET initial_filled_quantity = ? WHERE id = ?").params(filled, id).update();
        }
        return new SubmitResult(id, filled, submissionStatus(filled, quantity, market), null);
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    java.util.Optional<MarketQuote> preview(AuthController.Account account, OrderController.Submission request) {
        return jdbc.sql("SELECT currency FROM instruments WHERE id = ?").param(request.instrumentId())
                .query(String.class).optional().map(currency -> quote(account.id(), request, currency,
                        currencies.rate(CurrencyService.other(currency), currency)));
    }

    private MarketQuote quote(UUID owner, OrderController.Submission request, String currency, BigDecimal conversionRate) {
        boolean buy = request.side() == OrderController.Side.BUY;
        BigDecimal budget = buy ? currencies.budget(owner, currency, conversionRate) : null;
        long remaining = request.quantity();
        BigDecimal total = BigDecimal.ZERO;
        String priority = buy ? "limit_price ASC, priority" : "limit_price DESC, priority";
        var offers = jdbc.sql("""
                SELECT limit_price, quantity - filled_quantity AS remaining
                FROM exchange_orders
                WHERE instrument_id = ? AND trader_id <> ? AND side = ? AND status = 'OPEN'
                  AND reservation_managed AND expires_at > CURRENT_TIMESTAMP
                ORDER BY
                """ + priority).params(request.instrumentId(), owner, buy ? "SELL" : "BUY")
                .query((row, index) -> new QuoteLevel(row.getBigDecimal("limit_price"), row.getLong("remaining"))).list();
        for (var offer : offers) {
            long fill = Math.min(remaining, offer.quantity());
            if (buy) {
                fill = budget.divideToIntegralValue(offer.price()).min(BigDecimal.valueOf(fill)).longValueExact();
            }
            if (fill == 0) {
                break;
            }
            BigDecimal cost = offer.price().multiply(BigDecimal.valueOf(fill));
            total = total.add(cost);
            if (buy) {
                budget = budget.subtract(cost);
            }
            remaining -= fill;
            if (remaining == 0) {
                break;
            }
        }
        return new MarketQuote(request.quantity() - remaining, total.stripTrailingZeros().toPlainString(), currency);
    }

    record MarketQuote(long filledQuantity, String total, String currency) {}
    private record QuoteLevel(BigDecimal price, long quantity) {}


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
                """).params(id, owner).query((row, index) -> cancellation(row)).optional().orElse(null);
        if (order == null) {
            return "ORDER_NOT_FOUND";
        }
        if ("CANCELLED".equals(order.status())) {
            return null;
        }
        if (!"OPEN".equals(order.status()) || !order.managed()) {
            return "ORDER_NOT_CANCELLABLE";
        }

        release(owner, order);
        jdbc.sql("UPDATE exchange_orders SET status = 'CANCELLED' WHERE id = ?").param(id).update();
        return null;
    }

    @Transactional
    void expireDueOrders() {
        lockMatching();
        var due = jdbc.sql("""
                SELECT o.id, o.trader_id, o.instrument_id, o.side, o.quantity - o.filled_quantity AS remaining,
                       o.limit_price, o.status, o.reservation_managed, i.currency
                FROM exchange_orders o JOIN instruments i ON i.id = o.instrument_id
                WHERE o.status = 'OPEN' AND o.reservation_managed AND o.expires_at <= CURRENT_TIMESTAMP
                ORDER BY o.expires_at, o.priority LIMIT 200
                """).query((row, index) -> new ExpiringOrder(row.getObject("id", UUID.class),
                        row.getObject("trader_id", UUID.class), cancellation(row))).list();
        for (var order : due) {
            release(order.owner(), order.reservation());
            jdbc.sql("UPDATE exchange_orders SET status = 'CANCELLED', expired_at = CURRENT_TIMESTAMP WHERE id = ?")
                    .param(order.id()).update();
        }
    }

    private static Cancellation cancellation(java.sql.ResultSet row) throws java.sql.SQLException {
        return new Cancellation(row.getObject("instrument_id", UUID.class), row.getString("side"), row.getLong("remaining"),
                row.getBigDecimal("limit_price"), row.getString("status"), row.getBoolean("reservation_managed"),
                row.getString("currency"));
    }

    private void release(UUID owner, Cancellation order) {
        int released = "BUY".equals(order.side())
                ? moveCash(owner, order.currency(), order.price().multiply(BigDecimal.valueOf(-order.remaining())))
                : moveShares(owner, order.instrumentId(), -order.remaining());
        if (released != 1) {
            throw new IllegalStateException("Order reservation is inconsistent");
        }
    }

    OrderPage list(UUID account, int limit, Long cursor) {
        var orders = jdbc.sql("""
                SELECT o.id, o.priority, o.instrument_id, i.symbol, i.currency, o.side, o.order_type,
                       o.quantity, o.filled_quantity, o.limit_price, o.expires_at,
                       CASE WHEN o.expired_at IS NOT NULL THEN 'EXPIRED' ELSE o.status END AS status,
                       COALESCE((SELECT SUM(price * quantity) FROM trades WHERE buy_order_id = o.id), 0)
                       + COALESCE((SELECT SUM(price * quantity) FROM trades WHERE sell_order_id = o.id), 0) AS filled_value
                FROM exchange_orders o JOIN instruments i ON i.id = o.instrument_id
                WHERE o.trader_id = :account AND (CAST(:cursor AS BIGINT) IS NULL OR o.priority < :cursor)
                ORDER BY o.priority DESC LIMIT :limit
                """).param("account", account).param("cursor", cursor).param("limit", limit + 1)
                .query((row, index) -> {
                    var price = row.getBigDecimal("limit_price");
                    var item = new OrderSummary(row.getObject("id", UUID.class), row.getObject("instrument_id", UUID.class),
                            row.getString("symbol"), row.getString("currency"), row.getString("side"), row.getString("order_type"),
                            row.getLong("quantity"), row.getLong("filled_quantity"),
                            price == null ? null : price.stripTrailingZeros().toPlainString(), row.getString("status"),
                            row.getObject("expires_at", OffsetDateTime.class),
                            row.getBigDecimal("filled_value").stripTrailingZeros().toPlainString());
                    return new OrderRow(row.getLong("priority"), item);
                }).list();
        String next = orders.size() > limit ? Long.toString(orders.get(limit - 1).priority()) : null;
        return new OrderPage(orders.stream().limit(limit).map(OrderRow::summary).toList(), next);
    }

    record OrderSummary(UUID id, UUID instrumentId, String symbol, String currency, String side, String type,
                        long quantity, long filledQuantity, String price, String status, OffsetDateTime expiresAt, String filledValue) {}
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
        BigDecimal budget = marketBuy ? currencies.available(owner, currency) : null;
        long remaining = quantity;
        while (remaining > 0) {
            var maker = jdbc.sql("""
                    SELECT id, trader_id, quantity - filled_quantity AS remaining, limit_price
                    FROM exchange_orders
                    WHERE instrument_id = :instrument AND trader_id <> :owner
                      AND status = 'OPEN' AND reservation_managed AND expires_at > CURRENT_TIMESTAMP AND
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
                UPDATE share_balances SET reserved = reserved - :fill,
                    invested_cost = CASE WHEN available + reserved = :fill THEN 0
                        ELSE round(invested_cost * (available + reserved - :fill) / (available + reserved), 16) END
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
                INSERT INTO share_balances (account_id, instrument_id, available, invested_cost) VALUES (?, ?, ?, ?)
                ON CONFLICT (account_id, instrument_id)
                DO UPDATE SET available = share_balances.available + EXCLUDED.available,
                              invested_cost = share_balances.invested_cost + EXCLUDED.invested_cost
                """).params(buyer, instrument, fill, proceeds).update();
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
    private record Previous(UUID id, UUID instrumentId, String side, String type, long quantity, BigDecimal price, long filled, Integer expiryDays) {}
    private record Maker(UUID id, UUID owner, long remaining, BigDecimal price) {}
    private record ExpiringOrder(UUID id, UUID owner, Cancellation reservation) {}
    private record Cancellation(UUID instrumentId, String side, long remaining, BigDecimal price,
                                String status, boolean managed, String currency) {}
}

