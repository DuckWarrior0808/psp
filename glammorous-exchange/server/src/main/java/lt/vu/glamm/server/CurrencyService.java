package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Profile("postgres")
class CurrencyService {
    private static final Logger LOG = LoggerFactory.getLogger(CurrencyService.class);
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI rateEndpoint;
    private volatile Rate latest;

    CurrencyService(JdbcClient jdbc, ObjectMapper json,
                    @Value("${glamm.fx.rate-url:https://api.frankfurter.dev/v2/rate/eur/usd?providers=ecb}") URI rateEndpoint,
                    @Value("${glamm.fx.eur-usd:}") String configuredRate) {
        this.jdbc = jdbc;
        this.json = json;
        this.rateEndpoint = configuredRate.isBlank() ? rateEndpoint : null;
        if (!configuredRate.isBlank()) {
            BigDecimal rate = new BigDecimal(configuredRate);
            if (rate.signum() <= 0) {
                throw new IllegalArgumentException("The configured EUR/USD rate must be positive");
            }
            latest = new Rate(rate, Instant.MAX);
        }
    }

    @Scheduled(initialDelay = 100, fixedDelay = 3_600_000, scheduler = "fxScheduler")
    void refresh() {
        if (rateEndpoint == null) {
            return;
        }
        try {
            var response = http.send(HttpRequest.newBuilder(rateEndpoint).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                LOG.warn("Currency provider returned HTTP {}", response.statusCode());
                return;
            }
            var body = json.readTree(response.body());
            var value = body.path("rate").decimalValue();
            if ("EUR".equals(body.path("base").stringValue()) && "USD".equals(body.path("quote").stringValue())
                    && value != null && value.signum() > 0) {
                latest = new Rate(value, Instant.now().plus(Duration.ofDays(4)));
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException | RuntimeException unavailable) {
            LOG.warn("Currency rate refresh failed: {}", unavailable.getClass().getSimpleName());
        }
    }

    BigDecimal rate(String source, String target) {
        if (source.equals(target)) {
            return BigDecimal.ONE;
        }
        var snapshot = latest;
        if (snapshot == null || !Instant.now().isBefore(snapshot.validUntil())
                || !supported(source) || !supported(target)) {
            return null;
        }
        return source.equals("EUR") ? snapshot.eurToUsd() : BigDecimal.ONE.divide(snapshot.eurToUsd(), 16, RoundingMode.DOWN);
    }

    static boolean supported(String currency) {
        return "EUR".equals(currency) || "USD".equals(currency);
    }

    static String other(String currency) {
        return "EUR".equals(currency) ? "USD" : "EUR";
    }

    BigDecimal available(UUID owner, String currency) {
        return jdbc.sql("SELECT available FROM cash_balances WHERE account_id = ? AND currency = ?")
                .params(owner, currency).query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
    }

    BigDecimal budget(UUID owner, String currency, BigDecimal conversionRate) {
        var available = available(owner, currency);
        return conversionRate == null ? available
                : available.add(available(owner, other(currency)).setScale(8, RoundingMode.DOWN).multiply(conversionRate).setScale(8, RoundingMode.DOWN));
    }

    // Call while holding the account write lock and inside the operation's transaction.
    boolean fund(UUID owner, String target, BigDecimal required, BigDecimal conversionRate) {
        var shortfall = required.subtract(available(owner, target));
        if (shortfall.signum() <= 0) {
            return true;
        }
        if (conversionRate == null) {
            return false;
        }

        String source = other(target);
        var debit = shortfall.divide(conversionRate, 8, RoundingMode.UP);
        int updated = jdbc.sql("""
                UPDATE cash_balances SET available = available - ?
                WHERE account_id = ? AND currency = ? AND available >= ?
                """).params(debit, owner, source, debit).update();
        if (updated != 1) {
            return false;
        }
        jdbc.sql("""
                INSERT INTO cash_balances (account_id, currency, available) VALUES (?, ?, ?)
                ON CONFLICT (account_id, currency) DO UPDATE SET available = cash_balances.available + EXCLUDED.available
                """).params(owner, target, shortfall).update();
        jdbc.sql("""
                INSERT INTO cash_conversions (account_id, source_currency, target_currency, source_amount, target_amount, rate)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(owner, source, target, debit, shortfall, conversionRate).update();
        return true;
    }

    private record Rate(BigDecimal eurToUsd, Instant validUntil) {}
}

