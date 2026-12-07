package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
@Profile("postgres")
class TradeHistoryService {
    private final JdbcClient jdbc;

    TradeHistoryService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<TradePage> trades(UUID instrument, int limit, Long cursor) {
        return currency(instrument).map(currency -> {
            var trades = jdbc.sql("""
                    SELECT id, price, quantity, executed_at FROM trades
                    WHERE instrument_id = :instrument AND (CAST(:cursor AS BIGINT) IS NULL OR id < :cursor)
                    ORDER BY id DESC LIMIT :limit
                    """).param("instrument", instrument).param("cursor", cursor).param("limit", limit + 1)
                    .query((row, index) -> new Trade(Long.toString(row.getLong("id")),
                            row.getBigDecimal("price").stripTrailingZeros().toPlainString(), row.getBigDecimal("quantity").stripTrailingZeros(),
                            row.getObject("executed_at", OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC)))
                    .list();
            if (trades.size() <= limit) {
                return new TradePage(currency, trades, null);
            }
            return new TradePage(currency, List.copyOf(trades.subList(0, limit)), trades.get(limit - 1).id());
        });
    }

    Optional<VwapSeries> vwap(UUID instrument, OffsetDateTime from, OffsetDateTime to, int minutes) {
        return currency(instrument).map(currency -> new VwapSeries(currency, jdbc.sql("""
                SELECT date_bin(make_interval(mins => :minutes), executed_at, :from) AS bucket,
                       SUM(quantity) AS volume, SUM(price * quantity) AS turnover
                FROM trades
                WHERE instrument_id = :instrument AND executed_at >= :from AND executed_at < :to
                GROUP BY 1 ORDER BY 1
                """).param("instrument", instrument).param("from", from).param("to", to).param("minutes", minutes)
                .query((row, index) -> {
                    var volume = row.getBigDecimal("volume");
                    var weightedPrice = row.getBigDecimal("turnover").divide(volume, 8, RoundingMode.HALF_UP);
                    return new Bucket(row.getObject("bucket", OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC),
                            volume.stripTrailingZeros(), weightedPrice.stripTrailingZeros().toPlainString());
                }).list()));
    }

    private Optional<String> currency(UUID instrument) {
        return jdbc.sql("SELECT currency FROM instruments WHERE id = ?").param(instrument).query(String.class).optional();
    }

    record Trade(String id, String price, BigDecimal quantity, OffsetDateTime executedAt) {}
    record TradePage(String currency, List<Trade> items, String nextCursor) {}
    record Bucket(OffsetDateTime start, BigDecimal volume, String vwap) {}
    record VwapSeries(String currency, List<Bucket> buckets) {}
}

