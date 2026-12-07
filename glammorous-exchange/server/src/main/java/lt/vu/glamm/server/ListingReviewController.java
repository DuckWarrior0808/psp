package lt.vu.glamm.server;

import static lt.vu.glamm.server.AuthController.problem;

import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1/listing-requests")
class ListingReviewController {
    private final AuthService auth;
    private final ListingRequests listings;

    ListingReviewController(AuthService auth, ListingRequests listings) {
        this.auth = auth;
        this.listings = listings;
    }

    @GetMapping
    ResponseEntity<?> list(@RequestHeader(name = "Authorization", required = false) String authorization) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        if (account.accountType() == AuthController.AccountType.TRADER) {
            return problem(HttpStatus.FORBIDDEN, "ISSUER_OR_ADMIN_REQUIRED", "Listing requests are available to issuers and administrators.");
        }
        return ResponseEntity.ok(listings.list(account));
    }

    @PostMapping("/{id}/decision")
    ResponseEntity<?> decide(@RequestHeader(name = "Authorization", required = false) String authorization,
                             @PathVariable("id") UUID id, @RequestBody Decision request) {
        var account = auth.authenticate(authorization);
        if (account == null) {
            return invalidSession();
        }
        if (account.accountType() != AuthController.AccountType.ADMIN) {
            return problem(HttpStatus.FORBIDDEN, "ADMIN_REQUIRED", "Only administrators can decide listing requests.");
        }
        String reason = request.reason() == null ? null : request.reason().strip();
        if (request.approved() == null || (reason != null && reason.length() > 500)
                || (!request.approved() && (reason == null || reason.isEmpty()))) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_DECISION", "A rejection requires a reason of 1 to 500 characters.");
        }
        String error = listings.decide(account.id(), id, request.approved(), reason);
        if (error == null) {
            return ResponseEntity.noContent().build();
        }
        return problem("REQUEST_NOT_FOUND".equals(error) ? HttpStatus.NOT_FOUND : HttpStatus.CONFLICT, error,
                "The listing request could not be decided.");
    }

    private static ResponseEntity<?> invalidSession() {
        return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
    }

    record Decision(Boolean approved, String reason) {}
}

