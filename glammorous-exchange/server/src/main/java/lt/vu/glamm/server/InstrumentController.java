package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.math.BigDecimal;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1/instruments")
class InstrumentController {
    private static final Pattern SYMBOL = Pattern.compile("[A-Z]{1,5}");
    private static final Pattern PRICE = Pattern.compile("[0-9]{1,12}(?:\\.[0-9]{1,8})?");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,128}");
    private final AuthService auth;
    private final InstrumentService instruments;
    private final OrderBookService orderBooks;
    private final ListingRequests listings;

    InstrumentController(AuthService auth, InstrumentService instruments, OrderBookService orderBooks, ListingRequests listings) {
        this.auth = auth;
        this.instruments = instruments;
        this.orderBooks = orderBooks;
        this.listings = listings;
    }

    @PostMapping
    ResponseEntity<?> issue(@RequestHeader(name = "Authorization", required = false) String authorization,
                            @RequestHeader(name = "Idempotency-Key", required = false) String key,
                            @RequestBody Issuance request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        if (account.accountType() != AuthController.AccountType.COMPANY) {
            return problem(HttpStatus.FORBIDDEN, "COMPANY_REQUIRED", "Only company accounts can issue shares.");
        }

        String symbol = normalizeCode(request.symbol());
        String name = request.companyName() == null ? "" : request.companyName().strip();
        String currency = normalizeCode(request.currency());
        if (!SYMBOL.matcher(symbol).matches() || name.isEmpty() || name.length() > 120
                || name.codePoints().anyMatch(Character::isISOControl) || !validCurrency(currency)
                || request.initialShareQuantity() == null || request.initialShareQuantity() <= 0
                || request.initialPrice() == null || !PRICE.matcher(request.initialPrice()).matches()
                || new BigDecimal(request.initialPrice()).signum() <= 0
                || (key != null && !KEY.matcher(key).matches())) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_ISSUANCE", "Provide 1 to 5 ticker letters, a company name, currency, share quantity and positive initial price.");
        }

        var normalized = new Issuance(symbol, name, currency, request.initialShareQuantity(),
                new BigDecimal(request.initialPrice()).stripTrailingZeros().toPlainString());
        if (listings.reviewRequired()) {
            var requestRecord = listings.queue(account.id(), normalized, key);
            return requestRecord == null ? problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "The idempotency key is already associated with a different listing request.")
                    : ResponseEntity.accepted().body(requestRecord);
        }
        var result = instruments.issue(account.id(), normalized, key);
        if (result.conflict() != null) {
            return problem(HttpStatus.CONFLICT, result.conflict(), "The symbol or idempotency key is already in use.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(new IssuedInstrument(result.id()));
    }

    @GetMapping
    ResponseEntity<?> list(@RequestHeader(name = "Authorization", required = false) String authorization,
                           @RequestParam(name = "limit", defaultValue = "20") int limit,
                           @RequestParam(name = "cursor", required = false) UUID cursor,
                           @RequestParam(name = "q", defaultValue = "") String query) {
        if (auth.authenticate(authorization) == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        if (limit < 1 || limit > 100) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_LIMIT", "Limit must be between 1 and 100.");
        }
        if (query.length() > 120 || query.codePoints().anyMatch(Character::isISOControl)) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_SEARCH", "Enter at most 120 search characters.");
        }
        return ResponseEntity.ok(instruments.list(limit, cursor, query.strip()));
    }

    @GetMapping("/company")
    ResponseEntity<?> company(@RequestHeader(name = "Authorization", required = false) String authorization) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        if (account.accountType() != AuthController.AccountType.COMPANY) {
            return problem(HttpStatus.FORBIDDEN, "COMPANY_REQUIRED", "Only company accounts can access an issuer dashboard.");
        }
        return ResponseEntity.ok(instruments.company(account.id()));
    }


    @GetMapping("/{id}/order-book")
    ResponseEntity<?> orderBook(@RequestHeader(name = "Authorization", required = false) String authorization,
                                @PathVariable("id") UUID id) {
        if (auth.authenticate(authorization) == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
        }
        var snapshot = orderBooks.read(id);
        if (snapshot.isEmpty()) {
            return problem(HttpStatus.NOT_FOUND, "INSTRUMENT_NOT_FOUND", "This instrument does not exist.");
        }
        return ResponseEntity.ok(snapshot.orElseThrow());
    }


    private static String normalizeCode(String input) {
        return input == null ? "" : input.strip().toUpperCase(Locale.ROOT);
    }

    private static boolean validCurrency(String currency) {
        try {
            Currency.getInstance(currency);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    record Issuance(String symbol, String companyName, String currency, Long initialShareQuantity, String initialPrice) {}
    record IssuedInstrument(UUID id) {}
    record Instrument(UUID id, String symbol, String companyName, String currency, String referenceProduct) {}
    record Page(List<Instrument> items, UUID nextCursor) {}
}

