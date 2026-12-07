package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1")
class MarketTriggersController {
    private static final Pattern PRICE = Pattern.compile("[0-9]{1,12}(?:\\.[0-9]{1,8})?");
    private static final Pattern KEY = Pattern.compile("[!-~]{1,128}");
    private final AuthService auth;
    private final MarketTriggers triggers;
    private final TradingQuantity quantities;

    MarketTriggersController(AuthService auth, MarketTriggers triggers, TradingQuantity quantities) {
        this.auth = auth;
        this.triggers = triggers;
        this.quantities = quantities;
    }

    @PostMapping("/stop-orders")
    ResponseEntity<?> stop(@RequestHeader(name = "Authorization", required = false) String authorization,
                           @RequestHeader(name = "Idempotency-Key", required = false) String key,
                           @RequestBody StopRequest request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        if (account.accountType() == AuthController.AccountType.ADMIN) {
            return problem(HttpStatus.FORBIDDEN, "TRADE_ROLE_REQUIRED", "Use a trader or company account to place a stop order.");
        }
        var trigger = price(request.triggerPrice());
        var limit = price(request.limitPrice());
        if (request.instrumentId() == null || request.side() == null || !quantities.valid(request.quantity()) || request.expirationDays() == null
                || request.expirationDays() < 1 || request.expirationDays() > 90 || trigger == null || limit == null
                || (key != null && !KEY.matcher(key).matches())) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_STOP", "Enter a side, quantity, trigger price, limit price and expiry of 1–90 days.");
        }
        var stop = triggers.createStop(account.id(), request.instrumentId(), request.side().name(), request.quantity(),
                trigger, limit, request.expirationDays(), key);
        if (stop == null) {
            return problem(HttpStatus.NOT_FOUND, "INSTRUMENT_NOT_FOUND", "This instrument does not exist.");
        }
        if (!stop.instrumentId().equals(request.instrumentId()) || !stop.side().equals(request.side().name())
                || stop.quantity().compareTo(request.quantity()) != 0 || stop.expirationDays() != request.expirationDays()
                || trigger.compareTo(new BigDecimal(stop.triggerPrice())) != 0
                || limit.compareTo(new BigDecimal(stop.limitPrice())) != 0) {
            return problem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "The key is already associated with a different stop order.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(stop);
    }

    @GetMapping("/stop-orders")
    ResponseEntity<?> stops(@RequestHeader(name = "Authorization", required = false) String authorization) {
        var account = auth.authenticate(authorization);
        return account == null ? invalidSession() : ResponseEntity.ok(triggers.stops(account.id()));
    }

    @DeleteMapping("/stop-orders/{id}")
    ResponseEntity<?> cancelStop(@RequestHeader(name = "Authorization", required = false) String authorization,
                                 @PathVariable("id") UUID id) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        return triggers.cancelStop(account.id(), id) ? ResponseEntity.noContent().build()
                : problem(HttpStatus.NOT_FOUND, "STOP_NOT_WAITING", "No waiting stop order with this ID.");
    }

    @PostMapping("/price-alerts")
    ResponseEntity<?> alert(@RequestHeader(name = "Authorization", required = false) String authorization,
                            @RequestBody AlertRequest request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        var target = price(request.targetPrice());
        if (request.instrumentId() == null || request.direction() == null || target == null) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_ALERT", "Choose a direction and a positive target price.");
        }
        var id = triggers.createAlert(account.id(), request.instrumentId(), request.direction().name(), target);
        return id == null ? problem(HttpStatus.NOT_FOUND, "INSTRUMENT_NOT_FOUND", "This instrument does not exist.")
                : ResponseEntity.status(HttpStatus.CREATED).body(Map.of("id", id));
    }

    @GetMapping("/price-alerts")
    ResponseEntity<?> alerts(@RequestHeader(name = "Authorization", required = false) String authorization) {
        var account = auth.authenticate(authorization);
        return account == null ? invalidSession() : ResponseEntity.ok(triggers.alerts(account.id()));
    }

    @DeleteMapping("/price-alerts/{id}")
    ResponseEntity<?> cancelAlert(@RequestHeader(name = "Authorization", required = false) String authorization,
                                  @PathVariable("id") UUID id) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        return triggers.cancelAlert(account.id(), id) ? ResponseEntity.noContent().build()
                : problem(HttpStatus.NOT_FOUND, "ALERT_NOT_WAITING", "No active price alert with this ID.");
    }

    private static BigDecimal price(String input) {
        if (input == null || !PRICE.matcher(input).matches()) {
            return null;
        }
        var decimal = new BigDecimal(input);
        return decimal.signum() > 0 ? decimal : null;
    }

    private static ResponseEntity<?> invalidSession() {
        return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
    }

    enum Direction { ABOVE, BELOW }
    record StopRequest(UUID instrumentId, OrderController.Side side, BigDecimal quantity, String triggerPrice,
                       String limitPrice, Integer expirationDays) {}
    record AlertRequest(UUID instrumentId, Direction direction, String targetPrice) {}
}

