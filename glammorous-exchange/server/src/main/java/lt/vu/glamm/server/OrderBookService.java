package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@Profile("postgres")
class OrderBookService {
    private final JdbcClient jdbc;

    OrderBookService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Snapshot> read(UUID instrumentId) {
        return jdbc.sql("""
                SELECT i.currency, i.book_revision, i.initial_share_quantity, latest.price AS last_price,
                       levels.side, levels.limit_price, levels.quantity
                FROM instruments i
                LEFT JOIN LATERAL (
                    SELECT price FROM trades WHERE instrument_id = i.id ORDER BY id DESC LIMIT 1
                ) latest ON TRUE
                LEFT JOIN LATERAL (
                    SELECT side, limit_price, SUM(quantity - filled_quantity) AS quantity
                    FROM exchange_orders
                    WHERE instrument_id = i.id AND status = 'OPEN'
                    GROUP BY side, limit_price
                ) levels ON TRUE
                WHERE i.id = ?
                ORDER BY CASE WHEN levels.side = 'BUY' THEN -levels.limit_price ELSE levels.limit_price END
                """).param(instrumentId).query(rows -> {
                    if (!rows.next()) {
                        return Optional.empty();
                    }

                    String currency = rows.getString("currency");
                    long revision = rows.getLong("book_revision");
                    var last = rows.getBigDecimal("last_price");
                    String currentPrice = last == null ? null : last.stripTrailingZeros().toPlainString();
                    long sharesOutstanding = rows.getLong("initial_share_quantity");
                    var bids = new ArrayList<Level>();
                    var asks = new ArrayList<Level>();
                    do {
                        String side = rows.getString("side");
                        if (side != null) {
                            var level = new Level(rows.getBigDecimal("limit_price").stripTrailingZeros().toPlainString(),
                                    rows.getBigDecimal("quantity").stripTrailingZeros());
                            (side.equals("BUY") ? bids : asks).add(level);
                        }
                    } while (rows.next());
                    return Optional.of(new Snapshot(currency, revision, currentPrice, sharesOutstanding, bids, asks));
                });
    }

    record Level(String price, BigDecimal quantity) {}
    record Snapshot(String currency, long revision, String currentPrice, long sharesOutstanding,
                    List<Level> bids, List<Level> asks) {}
}

