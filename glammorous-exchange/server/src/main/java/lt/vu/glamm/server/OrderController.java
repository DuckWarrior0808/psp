package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1/orders")
class OrderController {
    private static final Pattern PRICE = Pattern.compile("[0-9]{1,12}(?:\\.[0-9]{1,8})?");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,128}");
    private final AuthService auth;
    private final OrderService orders;
    private final TradingQuantity quantities;

    OrderController(AuthService auth, OrderService orders, TradingQuantity quantities) {
        this.auth = auth;
        this.orders = orders;
        this.quantities = quantities;
    }

    @PostMapping
    ResponseEntity<?> submit(@RequestHeader(name = "Authorization", required = false) String authorization,
                             @RequestHeader(name = "Idempotency-Key", required = false) String key,
                             @RequestBody Submission request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return error("INVALID_SESSION");
        }
        if (request.instrumentId() == null || request.side() == null || request.type() == null
                || !quantities.valid(request.quantity()) || (key != null && !KEY.matcher(key).matches())) {
            return error("INVALID_ORDER");
        }

        BigDecimal limit = null;
        if (request.type() == Type.LIMIT) {
            if (request.price() == null || !PRICE.matcher(request.price()).matches()) {
                return error("INVALID_ORDER");
            }
            if (request.expirationDays() != null
                    && (request.expirationDays() < 1 || request.expirationDays() > 90)) {
                return problem(HttpStatus.BAD_REQUEST, "INVALID_EXPIRY", "Limit orders must expire in 1 to 90 days.");
            }
            limit = new BigDecimal(request.price());
            if (limit.signum() <= 0) {
                return error("INVALID_ORDER");
            }
        } else if (request.price() != null || request.expirationDays() != null) {
            return error("INVALID_ORDER");
        }
        if (request.confirmedQuantity() != null || request.confirmedTotal() != null) {
            if (request.type() != Type.MARKET || !quantities.valid(request.confirmedQuantity())
                    || request.confirmedTotal() == null || !request.confirmedTotal().matches("[0-9]{1,32}(?:\\.[0-9]{1,16})?")) {
                return error("INVALID_ORDER");
            }
        }
        var result = orders.submit(account, request, limit, key);
        if (result.error() != null) {
            return error(result.error());
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(new Accepted(result.id(), result.filled(), result.status()));
    }

    @PostMapping("/preview")
    ResponseEntity<?> preview(@RequestHeader(name = "Authorization", required = false) String authorization,
                              @RequestBody Submission request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return error("INVALID_SESSION");
        }
        if (request.instrumentId() == null || request.side() == null || request.type() != Type.MARKET
                || !quantities.valid(request.quantity()) || request.price() != null
                || request.expirationDays() != null) {
            return error("INVALID_ORDER");
        }
        return orders.preview(account, request).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> error("INSTRUMENT_NOT_FOUND"));
    }


    @GetMapping
    ResponseEntity<?> list(@RequestHeader(name = "Authorization", required = false) String authorization,
                           @RequestParam(name = "limit", defaultValue = "20") int limit,
                           @RequestParam(name = "cursor", required = false) Long cursor) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return error("INVALID_SESSION");
        }
        if (limit < 1 || limit > 100 || (cursor != null && cursor <= 0)) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Use a limit between 1 and 100 and a valid cursor.");
        }
        return ResponseEntity.ok(orders.list(account.id(), limit, cursor));
    }

    @DeleteMapping("/{id}")
    ResponseEntity<?> cancel(@RequestHeader(name = "Authorization", required = false) String authorization,
                             @PathVariable("id") UUID id) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return error("INVALID_SESSION");
        }
        String failure = orders.cancel(account.id(), id);
        return failure == null ? ResponseEntity.noContent().build() : error(failure);
    }

    private static ResponseEntity<?> error(String code) {
        return switch (code) {
            case "INVALID_SESSION" -> problem(HttpStatus.UNAUTHORIZED, code, "A valid bearer token is required.");
            case "INVALID_ORDER" -> problem(HttpStatus.BAD_REQUEST, code, "Provide a side and permitted positive share quantity. LIMIT requires a positive decimal price; MARKET omits price.");
            case "TRADE_ROLE_REQUIRED" -> problem(HttpStatus.FORBIDDEN, code, "Use a trader or company account to place an order.");
            case "ISSUER_SELL_ONLY" -> problem(HttpStatus.FORBIDDEN, code, "A company may only sell shares it issued.");
            case "INSTRUMENT_NOT_FOUND" -> problem(HttpStatus.NOT_FOUND, code, "This instrument does not exist.");
            case "MARKET_CONFIRMATION_REQUIRED" -> problem(HttpStatus.CONFLICT, code, "Confirm the current market quote before executing a partial order.");
            case "ORDER_NOT_FOUND" -> problem(HttpStatus.NOT_FOUND, code, "This order does not exist.");
            case "IDEMPOTENCY_CONFLICT" -> problem(HttpStatus.CONFLICT, code, "The key is already associated with a different order.");
            case "INSUFFICIENT_FUNDS" -> problem(HttpStatus.CONFLICT, code, "The order exceeds available cash.");
            case "INSUFFICIENT_SHARES" -> problem(HttpStatus.CONFLICT, code, "The order exceeds available shares.");
            default -> problem(HttpStatus.CONFLICT, code, "This order cannot be cancelled.");
        };
    }

    enum Side { BUY, SELL }

    enum Type { LIMIT, MARKET }

    record Submission(UUID instrumentId, Side side, Type type, BigDecimal quantity, String price, Integer expirationDays,
                      BigDecimal confirmedQuantity, String confirmedTotal) {}
    record Accepted(UUID id, BigDecimal filledQuantity, String status) {}
}

