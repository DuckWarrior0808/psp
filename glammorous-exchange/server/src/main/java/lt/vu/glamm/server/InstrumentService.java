package lt.vu.glamm.server;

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

    InstrumentService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    IssueResult issue(UUID issuer, InstrumentController.Issuance request, String key) {
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO instruments (id, issuer_id, symbol, company_name, currency, initial_share_quantity, idempotency_key)
                VALUES (:id, :issuer, :symbol, :name, :currency, :quantity, :key)
                ON CONFLICT DO NOTHING
                """).param("id", id).param("issuer", issuer).param("symbol", request.symbol())
                .param("name", request.companyName()).param("currency", request.currency())
                .param("quantity", request.initialShareQuantity()).param("key", key).update();
        if (inserted == 1) {
            jdbc.sql("""
                    INSERT INTO share_balances (account_id, instrument_id, available) VALUES (?, ?, ?)
                    """).params(issuer, id, request.initialShareQuantity()).update();
            return new IssueResult(id, null);
        }

        if (key != null) {
            var previous = jdbc.sql("""
                    SELECT id, symbol, company_name, currency, initial_share_quantity
                    FROM instruments WHERE issuer_id = ? AND idempotency_key = ?
                    """).params(issuer, key)
                    .query((row, index) -> new PreviousIssue(row.getObject("id", UUID.class),
                            new InstrumentController.Issuance(row.getString("symbol"), row.getString("company_name"),
                                    row.getString("currency"), row.getLong("initial_share_quantity"))))
                    .optional().orElse(null);
            if (previous != null) {
                return previous.request().equals(request) ? new IssueResult(previous.id(), null)
                        : new IssueResult(null, "IDEMPOTENCY_CONFLICT");
            }
        }

        return new IssueResult(null, "SYMBOL_IN_USE");
    }

    InstrumentController.Page list(int limit, UUID cursor) {
        var query = jdbc.sql("""
                SELECT id, symbol, company_name, currency FROM instruments
                WHERE CAST(:cursor AS UUID) IS NULL OR id > :cursor
                ORDER BY id LIMIT :limit
                """).param("cursor", cursor).param("limit", limit + 1);
        var items = query.query((row, index) -> new InstrumentController.Instrument(row.getObject("id", UUID.class),
                row.getString("symbol"), row.getString("company_name"), row.getString("currency"))).list();
        if (items.size() <= limit) {
            return new InstrumentController.Page(items, null);
        }
        return new InstrumentController.Page(List.copyOf(items.subList(0, limit)), items.get(limit - 1).id());
    }

    record IssueResult(UUID id, String conflict) {}
    private record PreviousIssue(UUID id, InstrumentController.Issuance request) {}
}

