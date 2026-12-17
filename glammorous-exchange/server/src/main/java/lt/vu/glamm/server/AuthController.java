package lt.vu.glamm.server;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("postgres")
@RequestMapping("/api/v1")
class AuthController {
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
    private static final Pattern TOKEN = Pattern.compile("(?i:Bearer) ([A-Za-z0-9_-]{43}|[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43})");
    private final AuthService auth;

    AuthController(AuthService auth) {
        this.auth = auth;
    }

    @PostMapping("/accounts")
    ResponseEntity<?> register(@RequestBody Registration request) {
        if (!validEmail(request.email()) || !validPassword(request.password())
                || request.password().length() < 6 || request.accountType() == null || request.displayName() == null
                || request.accountType() == AccountType.ADMIN || request.displayName().isBlank() || request.displayName().strip().length() > 20
                || request.displayName().codePoints().anyMatch(Character::isISOControl)) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_REGISTRATION",
                    "Provide a name of up to 20 characters, an email, a password of 6 to 128 characters and a valid account type.");
        }
        var account = auth.register(request.email().strip(), request.password(), request.accountType(), request.displayName().strip());
        if (account == null) {
            return problem(HttpStatus.CONFLICT, "EMAIL_IN_USE", "An account already uses this email.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(account);
    }

    @PostMapping("/sessions")
    ResponseEntity<?> login(@RequestBody Credentials request) {
        if (!validEmail(request.email()) || !validPassword(request.password())) {
            return problem(HttpStatus.BAD_REQUEST, "INVALID_CREDENTIALS_FORMAT", "Provide a valid email and password.");
        }
        var session = auth.login(request.email().strip(), request.password());
        if (session == null) {
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Email or password is incorrect.");
        }
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(session);
    }

    @DeleteMapping("/sessions/current")
    ResponseEntity<?> logout(@RequestHeader(name = "Authorization", required = false) String authorization) {
        String token = bearerToken(authorization);
        if (token != null && auth.revoke(token)) {
            return ResponseEntity.noContent().build();
        }
        return problem(HttpStatus.UNAUTHORIZED, "INVALID_SESSION", "A valid bearer token is required.");
    }

    static String bearerToken(String authorization) {
        if (authorization != null && authorization.length() <= 512) {
            var match = TOKEN.matcher(authorization);
            if (match.matches()) {
                return match.group(1);
            }
        }
        return null;
    }

    private static boolean validEmail(String email) {
        return email != null && email.length() <= 254 && EMAIL.matcher(email.strip()).matches();
    }

    private static boolean validPassword(String password) {
        return password != null && !password.isBlank() && password.length() <= 128;
    }

    static ResponseEntity<ProblemDetail> problem(HttpStatus status, String code, String message) {
        var problem = ProblemDetail.forStatusAndDetail(status, message);
        problem.setProperty("code", code);
        var response = ResponseEntity.status(status);
        if (status == HttpStatus.UNAUTHORIZED) {
            response.header("WWW-Authenticate", "Bearer");
        }
        return response.body(problem);
    }

    enum AccountType { TRADER, COMPANY, ADMIN }

    record Registration(String email, String password, AccountType accountType, String displayName) {}
    record Credentials(String email, String password) {}
    record Account(UUID id, AccountType accountType) {}
    record Session(String token, OffsetDateTime expiresAt, AccountType accountType) {}
}

