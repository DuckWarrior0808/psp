package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1/instruments/{id}")
class TradeHistoryController {
    private final AuthService auth;
    private final TradeHistoryService history;

    TradeHistoryController(AuthService auth, TradeHistoryService history) {
        this.auth = auth;
        this.history = history;
    }

    @GetMapping("/trades")
    ResponseEntity<?> trades(@RequestHeader(name = "Authorization", required = false) String authorization,
                             @PathVariable("id") UUID id,
                             @RequestParam(name = "limit", defaultValue = "20") int limit,
                             @RequestParam(name = "cursor", required = false) Long cursor) {
        if (auth.authenticate(authorization) == null) {
            return invalidSession();
        }
        if (limit < 1 || limit > 100 || (cursor != null && cursor <= 0)) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_PAGE", "Use a limit between 1 and 100 and a valid cursor.");
        }
        return history.trades(id, limit, cursor).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(TradeHistoryController::notFound);
    }

    @GetMapping("/vwap")
    ResponseEntity<?> vwap(@RequestHeader(name = "Authorization", required = false) String authorization,
                           @PathVariable("id") UUID id,
                           @RequestParam("from") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
                           @RequestParam("to") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
                           @RequestParam("interval") String interval) {
        if (auth.authenticate(authorization) == null) {
            return invalidSession();
        }
        int minutes = switch (interval) {
            case "1m" -> 1;
            case "5m" -> 5;
            case "1h" -> 60;
            case "1d" -> 1440;
            default -> 0;
        };
        Duration window = Duration.between(from, to);
        if (minutes == 0 || window.isNegative() || window.isZero()
                || window.compareTo(Duration.ofMinutes(minutes * 1000L)) > 0) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_VWAP_RANGE",
                    "Use a positive time range of at most 1000 buckets and interval 1m, 5m, 1h or 1d.");
        }
        return history.vwap(id, from, to, minutes).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(TradeHistoryController::notFound);
    }

    private static ResponseEntity<?> invalidSession() {
        return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
    }

    private static ResponseEntity<?> notFound() {
        return problem(HttpStatus.NOT_FOUND, "INSTRUMENT_NOT_FOUND", "This instrument does not exist.");
    }
}

