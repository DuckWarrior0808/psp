package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Profile("postgres")
class ListingRequests {
    private final JdbcClient jdbc;
    private final InstrumentService instruments;
    private final boolean reviewRequired;

    ListingRequests(JdbcClient jdbc, InstrumentService instruments,
                    @Value("${glamm.listing.approval-required:false}") boolean reviewRequired) {
        this.jdbc = jdbc;
        this.instruments = instruments;
        this.reviewRequired = reviewRequired;
    }

    boolean reviewRequired() {
        return reviewRequired;
    }

    @Transactional
    Request queue(UUID issuer, InstrumentController.Issuance issue, String key) {
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO listing_requests (id, issuer_id, symbol, company_name, currency,
                    share_quantity, initial_price, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (issuer_id, idempotency_key) DO NOTHING
                """).param(id).param(issuer).param(issue.symbol()).param(issue.companyName()).param(issue.currency())
                .param(issue.initialShareQuantity()).param(new BigDecimal(issue.initialPrice())).param(key).update();
        if (inserted == 1) {
            return find(id);
        }
        var previousId = jdbc.sql("SELECT id FROM listing_requests WHERE issuer_id = ? AND idempotency_key = ?")
                .params(issuer, key).query(UUID.class).single();
        var previous = find(previousId);
        return Objects.equals(previous.issuance(), issue) ? previous : null;
    }

    List<Request> list(AuthController.Account account) {
        boolean admin = account.accountType() == AuthController.AccountType.ADMIN;
        return jdbc.sql("""
                SELECT * FROM listing_requests WHERE (:admin OR issuer_id = :account)
                ORDER BY CASE WHEN status = 'PENDING' THEN 0 ELSE 1 END, created_at DESC, id LIMIT 100
                """).param("admin", admin).param("account", account.id()).query((row, index) -> request(row)).list();
    }

    @Transactional
    String decide(UUID reviewer, UUID id, boolean approved, String reason) {
        var request = jdbc.sql("SELECT * FROM listing_requests WHERE id = ? FOR UPDATE").param(id)
                .query((row, index) -> request(row)).optional().orElse(null);
        if (request == null) {
            return "REQUEST_NOT_FOUND";
        }
        if (!"PENDING".equals(request.status())) {
            return "REQUEST_ALREADY_DECIDED";
        }

        UUID instrument = null;
        if (approved) {
            var result = instruments.issue(request.issuerId(), request.issuance(), null);
            if (result.conflict() != null) {
                return result.conflict();
            }
            instrument = result.id();
        }
        jdbc.sql("""
                UPDATE listing_requests SET status = :status, instrument_id = :instrument,
                    decided_by = :reviewer, decided_at = CURRENT_TIMESTAMP, reason = :reason WHERE id = :id
                """).param("status", approved ? "APPROVED" : "REJECTED").param("instrument", instrument)
                .param("reviewer", reviewer).param("reason", reason).param("id", id).update();
        return null;
    }

    private Request find(UUID id) {
        return jdbc.sql("SELECT * FROM listing_requests WHERE id = ?").param(id).query((row, idx) -> request(row)).single();
    }

    private static Request request(java.sql.ResultSet row) throws java.sql.SQLException {
        var issuance = new InstrumentController.Issuance(row.getString("symbol"), row.getString("company_name"),
                row.getString("currency"), row.getLong("share_quantity"),
                row.getBigDecimal("initial_price").stripTrailingZeros().toPlainString());
        return new Request(row.getObject("id", UUID.class), row.getObject("issuer_id", UUID.class), issuance,
                row.getString("status"), row.getObject("instrument_id", UUID.class), row.getString("reason"),
                row.getObject("created_at", OffsetDateTime.class));
    }

    record Request(UUID id, UUID issuerId, InstrumentController.Issuance issuance, String status, UUID instrumentId,
                   String reason, OffsetDateTime createdAt) {}
}

