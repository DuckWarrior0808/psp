package lt.vu.glamm.server;

import java.math.BigInteger;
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
                SELECT i.currency, i.book_revision, levels.side, levels.limit_price, levels.quantity
                FROM instruments i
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
                    var bids = new ArrayList<Level>();
                    var asks = new ArrayList<Level>();
                    do {
                        String side = rows.getString("side");
                        if (side != null) {
                            var level = new Level(rows.getBigDecimal("limit_price").stripTrailingZeros().toPlainString(),
                                    rows.getBigDecimal("quantity").toBigIntegerExact());
                            (side.equals("BUY") ? bids : asks).add(level);
                        }
                    } while (rows.next());
                    return Optional.of(new Snapshot(currency, revision, bids, asks));
                });
    }

    record Level(String price, BigInteger quantity) {}
    record Snapshot(String currency, long revision, List<Level> bids, List<Level> asks) {}
}

