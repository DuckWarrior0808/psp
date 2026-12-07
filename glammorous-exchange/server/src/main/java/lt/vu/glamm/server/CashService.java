package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class CashService {
    private final JdbcClient jdbc;

    CashService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    TransferResult transfer(UUID account, String currency, CashController.Direction direction,
                            BigDecimal amount, String key) {
        jdbc.sql("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE").param(account).query(UUID.class).single();

        if (key != null) {
            var existing = jdbc.sql("""
                    SELECT id, direction, amount, currency, created_at FROM cash_transfers
                    WHERE account_id = ? AND idempotency_key = ?
                    """).params(account, key).query(CashService::entry).optional();
            if (existing.isPresent()) {
                var previous = existing.orElseThrow();
                boolean sameTransfer = previous.currency().equals(currency) && previous.direction() == direction
                        && new BigDecimal(previous.amount()).compareTo(amount) == 0;
                return sameTransfer ? new TransferResult(previous, null)
                        : new TransferResult(null, "IDEMPOTENCY_CONFLICT");
            }
        }

        if (direction == CashController.Direction.DEPOSIT) {
            jdbc.sql("""
                    INSERT INTO cash_balances (account_id, currency, available) VALUES (?, ?, ?)
                    ON CONFLICT (account_id, currency)
                    DO UPDATE SET available = cash_balances.available + EXCLUDED.available
                    """).params(account, currency, amount).update();
        } else {
            int updated = jdbc.sql("""
                    UPDATE cash_balances SET available = available - ?
                    WHERE account_id = ? AND currency = ? AND available >= ?
                    """).params(amount, account, currency, amount).update();
            if (updated == 0) {
                return new TransferResult(null, "INSUFFICIENT_FUNDS");
            }
        }

        var created = jdbc.sql("""
                INSERT INTO cash_transfers (id, account_id, currency, direction, amount, idempotency_key)
                VALUES (:id, :account, :currency, :direction, :amount, :key)
                RETURNING id, direction, amount, currency, created_at
                """).param("id", UUID.randomUUID()).param("account", account).param("currency", currency)
                .param("direction", direction.name()).param("amount", amount).param("key", key)
                .query(CashService::entry).single();
        return new TransferResult(created, null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    CashController.Portfolio portfolio(UUID account) {
        var holdings = jdbc.sql("""
                SELECT i.id, i.symbol, b.available, b.reserved
                FROM share_balances b JOIN instruments i ON i.id = b.instrument_id
                WHERE b.account_id = ? AND (b.available > 0 OR b.reserved > 0)
                ORDER BY i.symbol
                """).param(account).query((row, index) -> new CashController.Holding(
                        row.getObject("id", UUID.class), row.getString("symbol"),
                        row.getLong("available"), row.getLong("reserved"))).list();
        return new CashController.Portfolio(balances(account), holdings);
    }


    private List<CashController.Balance> balances(UUID account) {
        return jdbc.sql("SELECT currency, available, reserved FROM cash_balances WHERE account_id = ? ORDER BY currency")
                .param(account).query((row, index) -> new CashController.Balance(row.getString("currency"),
                        decimal(row.getBigDecimal("available")), decimal(row.getBigDecimal("reserved")))).list();
    }

    private static CashController.Entry entry(ResultSet row, int index) throws SQLException {
        return new CashController.Entry(row.getObject("id", UUID.class),
                CashController.Direction.valueOf(row.getString("direction")), decimal(row.getBigDecimal("amount")),
                row.getString("currency"), row.getObject("created_at", OffsetDateTime.class).withOffsetSameInstant(ZoneOffset.UTC));
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    record TransferResult(CashController.Entry entry, String conflict) {}
}

