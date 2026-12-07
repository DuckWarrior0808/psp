package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
@Profile("postgres")
class SandboxDeposits {
    private static final URI STRIPE = URI.create("https://api.stripe.com/v1/payment_intents");
    private final String testKey;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    SandboxDeposits(@Value("${glamm.payments.stripe-test-key:}") String testKey, ObjectMapper json) {
        this.testKey = testKey;
        this.json = json;
        if (!testKey.isBlank() && !testKey.startsWith("sk_test_")) {
            throw new IllegalArgumentException("Only a Stripe sandbox secret key is supported.");
        }
    }

    Result authorize(UUID account, String currency, BigDecimal amount, String key) {
        if (testKey.isBlank()) {
            return new Result(null, null);
        }
        if (key == null) {
            return new Result(null, "DEPOSIT_KEY_REQUIRED");
        }
        long cents;
        try {
            cents = amount.movePointRight(2).longValueExact();
            if (cents < 50 || cents > 99_999_999) {
                return new Result(null, "INVALID_SANDBOX_AMOUNT");
            }
        } catch (ArithmeticException invalid) {
            return new Result(null, "INVALID_SANDBOX_AMOUNT");
        }
        String idempotency = "glamm-deposit-" + account + "-" + key;
        String body = "amount=" + cents + "&currency=" + currency.toLowerCase(Locale.ROOT)
                + "&payment_method_types%5B%5D=card&payment_method=pm_card_visa&confirm=true";
        try {
            var response = http.send(HttpRequest.newBuilder(STRIPE).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + testKey)
                    .header("Idempotency-Key", idempotency)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            var result = json.readTree(response.body());
            String reference = result.path("id").stringValue();
            if (response.statusCode() / 100 == 2 && result.path("livemode").isBoolean()
                    && !result.path("livemode").asBoolean() && "succeeded".equals(result.path("status").stringValue())
                    && result.path("amount_received").asLong() == cents
                    && currency.equalsIgnoreCase(result.path("currency").stringValue())
                    && reference != null && reference.startsWith("pi_")) {
                return new Result(reference, null);
            }
            return new Result(null, response.statusCode() >= 500 ? "DEPOSIT_PROVIDER_UNAVAILABLE" : "DEPOSIT_PROVIDER_DECLINED");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return new Result(null, "DEPOSIT_PROVIDER_UNAVAILABLE");
        } catch (java.io.IOException | RuntimeException unavailable) {
            return new Result(null, "DEPOSIT_PROVIDER_UNAVAILABLE");
        }
    }

    record Result(String reference, String error) {}
}

