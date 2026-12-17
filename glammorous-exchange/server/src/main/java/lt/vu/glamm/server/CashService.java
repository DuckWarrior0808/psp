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
    private final CurrencyService currencies;
    private final SandboxDeposits deposits;

    CashService(JdbcClient jdbc, CurrencyService currencies, SandboxDeposits deposits) {
        this.jdbc = jdbc;
        this.currencies = currencies;
        this.deposits = deposits;
    }

    @Transactional
    TransferResult transfer(UUID account, String currency, CashController.Direction direction,
                            BigDecimal amount, String key) {
        String primary = jdbc.sql("SELECT primary_currency FROM accounts WHERE id = ? FOR NO KEY UPDATE")
                .param(account).query(String.class).single();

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

        if (!primary.equals(currency)) {
            return new TransferResult(null, "CURRENCY_MUST_MATCH_PRIMARY");
        }
        String reference = null;
        if (direction == CashController.Direction.DEPOSIT) {
            var authorization = deposits.authorize(account, currency, amount, key);
            if (authorization.error() != null) {
                return new TransferResult(null, authorization.error());
            }
            reference = authorization.reference();
            jdbc.sql("""
                    INSERT INTO cash_balances (account_id, currency, available) VALUES (?, ?, ?)
                    ON CONFLICT (account_id, currency)
                    DO UPDATE SET available = cash_balances.available + EXCLUDED.available
                    """).params(account, currency, amount).update();
        } else {
            if (!currencies.fund(account, currency, amount, currencies.rate(CurrencyService.other(currency), currency))) {
                return new TransferResult(null, "INSUFFICIENT_FUNDS");
            }
            int updated = jdbc.sql("""
                    UPDATE cash_balances SET available = available - ?
                    WHERE account_id = ? AND currency = ? AND available >= ?
                    """).params(amount, account, currency, amount).update();
            if (updated == 0) {
                throw new IllegalStateException("Could not withdraw funded cash");
            }
        }

        var created = jdbc.sql("""
                INSERT INTO cash_transfers (id, account_id, currency, direction, amount, idempotency_key, sandbox_reference)
                VALUES (:id, :account, :currency, :direction, :amount, :key, :reference)
                RETURNING id, direction, amount, currency, created_at
                """).param("id", UUID.randomUUID()).param("account", account).param("currency", currency)
                .param("direction", direction.name()).param("amount", amount).param("key", key).param("reference", reference)
                .query(CashService::entry).single();
        return new TransferResult(created, null);
    }

    void seedSimulationBalance(UUID account, BigDecimal amount) {
        jdbc.sql("""
                INSERT INTO cash_balances (account_id, currency, available)
                SELECT id, 'EUR', :amount FROM accounts WHERE id = :account AND system_account
                ON CONFLICT (account_id, currency) DO NOTHING
                """).param("account", account).param("amount", amount).update();
    }

    void refillSimulationBalance(UUID account, String currency, BigDecimal below, BigDecimal amount) {
        jdbc.sql("""
                INSERT INTO cash_balances (account_id, currency, available)
                SELECT id, :currency, :amount FROM accounts WHERE id = :account AND system_account
                ON CONFLICT (account_id, currency)
                DO UPDATE SET available = cash_balances.available + EXCLUDED.available
                WHERE cash_balances.available < :below
                """).param("account", account).param("currency", currency).param("below", below)
                .param("amount", amount).update();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    CashController.Portfolio portfolio(UUID account) {
        var holdings = jdbc.sql("""
                SELECT i.id, i.symbol, i.currency, b.available, b.reserved, b.invested_cost, latest.price
                FROM share_balances b JOIN instruments i ON i.id = b.instrument_id
                LEFT JOIN LATERAL (
                    SELECT price FROM trades WHERE instrument_id = i.id ORDER BY id DESC LIMIT 1
                ) latest ON TRUE
                WHERE b.account_id = ? AND (b.available > 0 OR b.reserved > 0)
                ORDER BY i.symbol
                """).param(account).query((row, index) -> {
                    var available = row.getBigDecimal("available").stripTrailingZeros();
                    var reserved = row.getBigDecimal("reserved").stripTrailingZeros();
                    var cost = row.getBigDecimal("invested_cost");
                    var price = row.getBigDecimal("price");
                    var value = price == null ? null : price.multiply(available.add(reserved));
                    var profit = value == null ? null : value.subtract(cost);
                    return new CashController.Holding(row.getObject("id", UUID.class), row.getString("symbol"),
                            available, reserved, row.getString("currency"), decimal(cost),
                            value == null ? null : decimal(value), profit == null ? null : decimal(profit),
                            percentage(profit, cost));
                }).list();
        var balances = balances(account);
        String currency = primaryCurrency(account);
        BigDecimal cashValue = BigDecimal.ZERO;
        for (var balance : balances) {
            var amount = new BigDecimal(balance.available()).add(new BigDecimal(balance.reserved()));
            cashValue = addConverted(cashValue, amount, balance.currency(), currency);
        }
        BigDecimal invested = BigDecimal.ZERO;
        BigDecimal marketValue = BigDecimal.ZERO;
        for (var holding : holdings) {
            invested = addConverted(invested, new BigDecimal(holding.investedCost()), holding.currency(), currency);
            marketValue = addConverted(marketValue, holding.marketValue() == null ? null : new BigDecimal(holding.marketValue()),
                    holding.currency(), currency);
        }
        var total = cashValue == null || marketValue == null ? null : cashValue.add(marketValue);
        var profit = marketValue == null || invested == null ? null : marketValue.subtract(invested);
        var valuation = new CashController.Valuation(money(cashValue), money(invested), money(marketValue),
                money(total), money(profit), percentage(profit, invested));
        return new CashController.Portfolio(balances, holdings, currency, valuation);
    }


    private BigDecimal addConverted(BigDecimal sum, BigDecimal amount, String source, String target) {
        if (sum == null || amount == null) {
            return null;
        }
        if (amount.signum() == 0) {
            return sum;
        }
        var rate = currencies.rate(source, target);
        return rate == null ? null : sum.add(amount.multiply(rate));
    }

    private static String percentage(BigDecimal profit, BigDecimal invested) {
        return profit == null || invested == null || invested.signum() == 0 ? null
                : decimal(profit.movePointRight(2).divide(invested, 2, java.math.RoundingMode.HALF_UP));
    }

    private static String money(BigDecimal value) {
        return value == null ? null : decimal(value.setScale(2, java.math.RoundingMode.HALF_UP));
    }

    String primaryCurrency(UUID account) {
        return jdbc.sql("SELECT primary_currency FROM accounts WHERE id = ?").param(account).query(String.class).single();
    }

    void setPrimaryCurrency(UUID account, String currency) {
        jdbc.sql("UPDATE accounts SET primary_currency = ? WHERE id = ?").params(currency, account).update();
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

