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
class InstrumentService {
    private final JdbcClient jdbc;
    private final OrderService orders;

    private final CurrencyService currencies;

    InstrumentService(JdbcClient jdbc, OrderService orders, CurrencyService currencies) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.currencies = currencies;
    }

    @Transactional
    IssueResult issue(UUID issuer, InstrumentController.Issuance request, String key) {
        var id = UUID.randomUUID();
        var price = new BigDecimal(request.initialPrice());
        int inserted = jdbc.sql("""
                INSERT INTO instruments (id, issuer_id, symbol, company_name, currency, initial_share_quantity, idempotency_key, initial_price)
                VALUES (:id, :issuer, :symbol, :name, :currency, :quantity, :key, :price)
                ON CONFLICT DO NOTHING
                """).param("id", id).param("issuer", issuer).param("symbol", request.symbol())
                .param("name", request.companyName()).param("currency", request.currency())
                .param("quantity", request.initialShareQuantity()).param("key", key).param("price", price).update();
        if (inserted == 1) {
            jdbc.sql("""
                    INSERT INTO share_balances (account_id, instrument_id, available) VALUES (?, ?, ?)
                    """).params(issuer, id, request.initialShareQuantity()).update();
            var issuerAccount = new AuthController.Account(issuer, AuthController.AccountType.COMPANY);
            var offer = new OrderController.Submission(id, OrderController.Side.SELL, OrderController.Type.LIMIT,
                    BigDecimal.valueOf(request.initialShareQuantity()), request.initialPrice(), 90, null, null);
            if (orders.submit(issuerAccount, offer, price, null).error() != null) {
                throw new IllegalStateException("Could not place the initial share offering");
            }
            return new IssueResult(id, null);
        }

        if (key != null) {
            var previous = jdbc.sql("""
                    SELECT id, symbol, company_name, currency, initial_share_quantity, initial_price
                    FROM instruments WHERE issuer_id = ? AND idempotency_key = ?
                    """).params(issuer, key)
                    .query((row, index) -> new PreviousIssue(row.getObject("id", UUID.class),
                            new InstrumentController.Issuance(row.getString("symbol"), row.getString("company_name"),
                                    row.getString("currency"), row.getLong("initial_share_quantity"),
                                    decimal(row.getBigDecimal("initial_price")))))
                    .optional().orElse(null);
            if (previous != null) {
                return previous.request().equals(request) ? new IssueResult(previous.id(), null)
                        : new IssueResult(null, "IDEMPOTENCY_CONFLICT");
            }
        }

        return new IssueResult(null, "SYMBOL_IN_USE");
    }

    InstrumentController.Page list(int limit, UUID cursor, String search) {
        var query = jdbc.sql("""
                SELECT id, symbol, company_name, currency, reference_product FROM instruments
                WHERE (CAST(:cursor AS UUID) IS NULL OR id > :cursor)
                  AND (strpos(lower(symbol), lower(:search)) > 0 OR strpos(lower(company_name), lower(:search)) > 0)
                ORDER BY id LIMIT :limit
                """).param("cursor", cursor).param("search", search).param("limit", limit + 1);
        var items = query.query((row, index) -> new InstrumentController.Instrument(row.getObject("id", UUID.class),
                row.getString("symbol"), row.getString("company_name"), row.getString("currency"),
                row.getString("reference_product"))).list();
        if (items.size() <= limit) {
            return new InstrumentController.Page(items, null);
        }
        return new InstrumentController.Page(List.copyOf(items.subList(0, limit)), items.get(limit - 1).id());
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    CompanyDashboard company(UUID issuer) {
        String primary = jdbc.sql("SELECT primary_currency FROM accounts WHERE id = ?")
                .param(issuer).query(String.class).single();
        var stocks = jdbc.sql("""
                SELECT i.id, i.symbol, i.company_name, i.currency, i.initial_share_quantity,
                       latest.price AS current_price, prior.price AS prior_price
                FROM instruments i
                LEFT JOIN LATERAL (
                    SELECT price FROM trades WHERE instrument_id = i.id ORDER BY id DESC LIMIT 1
                ) latest ON TRUE
                LEFT JOIN LATERAL (
                    SELECT price FROM trades WHERE instrument_id = i.id AND executed_at <= CURRENT_TIMESTAMP - INTERVAL '24 hours'
                    ORDER BY executed_at DESC, id DESC LIMIT 1
                ) prior ON TRUE
                WHERE i.issuer_id = ?
                ORDER BY i.symbol
                """).param(issuer).query((row, index) -> {
                    var price = row.getBigDecimal("current_price");
                    var older = row.getBigDecimal("prior_price");
                    long shares = row.getLong("initial_share_quantity");
                    String currency = row.getString("currency");
                    var rate = currencies.rate(currency, primary);
                    var marketValue = price == null || rate == null ? null : price.multiply(BigDecimal.valueOf(shares)).multiply(rate);
                    var change = price == null || older == null ? null
                            : price.subtract(older).movePointRight(2).divide(older, 2, java.math.RoundingMode.HALF_UP);
                    return new ListedStock(row.getObject("id", UUID.class), row.getString("symbol"),
                            row.getString("company_name"), currency, shares, decimal(price), marketValue, decimal(change));
                }).list();
        var sorted = stocks.stream().sorted(java.util.Comparator.comparing(ListedStock::marketValue,
                java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())).thenComparing(ListedStock::symbol)).toList();
        var outstanding = stocks.stream().map(stock -> java.math.BigInteger.valueOf(stock.sharesOutstanding()))
                .reduce(java.math.BigInteger.ZERO, java.math.BigInteger::add);
        BigDecimal value = stocks.stream().anyMatch(stock -> stock.marketValue() == null) ? null
                : stocks.stream().map(ListedStock::marketValue).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new CompanyDashboard(primary, outstanding, value == null ? null
                : decimal(value.setScale(2, java.math.RoundingMode.HALF_UP)), sorted);
    }

    record ListedStock(UUID id, String symbol, String companyName, String currency, long sharesOutstanding,
                       String price, BigDecimal marketValue, String change24h) {}
    record CompanyDashboard(String currency, java.math.BigInteger sharesOutstanding, String marketValue,
                            List<ListedStock> stocks) {}


    private static String decimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    record IssueResult(UUID id, String conflict) {}
    private record PreviousIssue(UUID id, InstrumentController.Issuance request) {}
}

