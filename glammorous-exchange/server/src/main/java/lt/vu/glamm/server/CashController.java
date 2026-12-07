package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1")
class CashController {
    private static final Pattern AMOUNT = Pattern.compile("[0-9]{1,12}(?:\\.[0-9]{1,8})?");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,128}");
    private final AuthService auth;
    private final CashService cash;

    CashController(AuthService auth, CashService cash) {
        this.auth = auth;
        this.cash = cash;
    }

    @PostMapping("/cash-transfers")
    ResponseEntity<?> transfer(@RequestHeader(name = "Authorization", required = false) String authorization,
                               @RequestHeader(name = "Idempotency-Key", required = false) String key,
                               @RequestBody TransferRequest request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        if (account.accountType() != AuthController.AccountType.TRADER) {
            return problem(HttpStatus.FORBIDDEN, "TRADER_REQUIRED", "Only traders can make cash transfers.");
        }

        String currency = request.currency() == null ? cash.primaryCurrency(account.id()) : normalizeCurrency(request.currency());
        if (currency == null || request.direction() == null || request.amount() == null
                || !AMOUNT.matcher(request.amount()).matches() || (key != null && !KEY.matcher(key).matches())) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_TRANSFER", "Provide a direction, currency and positive decimal amount.");
        }
        var amount = new BigDecimal(request.amount());
        if (amount.signum() <= 0) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_TRANSFER", "The amount must be positive.");
        }

        var result = cash.transfer(account.id(), currency, request.direction(), amount, key);
        if (result.conflict() != null) {
            HttpStatus status = switch (result.conflict()) {
                case "DEPOSIT_KEY_REQUIRED", "INVALID_SANDBOX_AMOUNT" -> HttpStatus.BAD_REQUEST;
                case "DEPOSIT_PROVIDER_DECLINED" -> HttpStatus.UNPROCESSABLE_CONTENT;
                case "DEPOSIT_PROVIDER_UNAVAILABLE" -> HttpStatus.SERVICE_UNAVAILABLE;
                default -> HttpStatus.CONFLICT;
            };
            return problem(status, result.conflict(),
                    switch (result.conflict()) {
                        case "DEPOSIT_KEY_REQUIRED" -> "Send an Idempotency-Key for sandbox deposits.";
                        case "INVALID_SANDBOX_AMOUNT" -> "Use two decimal places and an amount within the sandbox limits.";
                        case "DEPOSIT_PROVIDER_DECLINED" -> "The sandbox deposit was declined.";
                        case "DEPOSIT_PROVIDER_UNAVAILABLE" -> "The sandbox is unavailable. Retry with the same idempotency key.";
                        case "CURRENCY_MUST_MATCH_PRIMARY" -> "Use the account primary currency for cash transfers.";
                        case "INSUFFICIENT_FUNDS" -> "The withdrawal exceeds the available balance.";
                        default -> "The key is already associated with a different transfer.";
                    });
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result.entry());
    }

    @PostMapping("/portfolio/primary-currency")
    ResponseEntity<?> primaryCurrency(@RequestHeader(name = "Authorization", required = false) String authorization,
                                      @RequestBody CurrencyPreference preference) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        if (!CurrencyService.supported(preference.currency())) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_CURRENCY", "Choose EUR or USD.");
        }
        cash.setPrimaryCurrency(account.id(), preference.currency());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/portfolio")
    ResponseEntity<?> portfolio(@RequestHeader(name = "Authorization", required = false) String authorization) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        return ResponseEntity.ok(cash.portfolio(account.id()));
    }

    private static String normalizeCurrency(String value) {
        if (value == null) {
            return null;
        }
        try {
            return Currency.getInstance(value.strip().toUpperCase(Locale.ROOT)).getCurrencyCode();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    enum Direction { DEPOSIT, WITHDRAWAL }

    record TransferRequest(Direction direction, String amount, String currency) {}
    record Entry(UUID id, Direction direction, String amount, String currency, OffsetDateTime createdAt) {}
    record Balance(String currency, String available, String reserved) {}
    record Holding(UUID instrumentId, String symbol, BigDecimal available, BigDecimal reserved, String currency,
                   String investedCost, String marketValue, String profitLoss, String returnPercentage) {}
    record CurrencyPreference(String currency) {}
    record Valuation(String cash, String investedCost, String investedValue, String total,
                     String profitLoss, String returnPercentage) {}
    record Portfolio(List<Balance> cash, List<Holding> shares, String primaryCurrency, Valuation valuation) {}
}

