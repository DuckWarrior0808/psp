package lt.vu.glamm.server;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;

@Service
@Profile("postgres")
class AuthService {
    private final JdbcClient jdbc;
    private final Pbkdf2PasswordEncoder passwords = new Pbkdf2PasswordEncoder(
            "", 16, 600_000, Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    private final String dummyHash = passwords.encode(UUID.randomUUID().toString());
    private final SecureRandom random = new SecureRandom();

    AuthService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    AuthController.Account register(String email, String password, AuthController.AccountType accountType) {
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO accounts (id, email, password_hash, account_type)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (lower(email)) DO NOTHING
                """).params(id, email, passwords.encode(password), accountType.name()).update();
        return inserted == 1 ? new AuthController.Account(id, accountType) : null;
    }

    AuthController.Session login(String email, String password) {
        var account = jdbc.sql("SELECT id, password_hash, account_type FROM accounts WHERE lower(email) = lower(?)")
                .param(email)
                .query((row, index) -> new StoredAccount(row.getObject("id", UUID.class), row.getString("password_hash"),
                        AuthController.AccountType.valueOf(row.getString("account_type"))))
                .optional().orElse(null);
        boolean matches = passwords.matches(password, account == null ? dummyHash : account.passwordHash());
        if (account == null || !matches) {
            return null;
        }

        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        var expiresAt = OffsetDateTime.now(ZoneOffset.UTC).plusHours(8).truncatedTo(ChronoUnit.MICROS);
        jdbc.sql("INSERT INTO account_sessions (token_hash, account_id, expires_at) VALUES (?, ?, ?)")
                .params(hashToken(token), account.id(), expiresAt).update();
        return new AuthController.Session(token, expiresAt, account.type());
    }

    AuthController.Account authenticate(String authorization) {
        String token = AuthController.bearerToken(authorization);
        if (token == null) {
            return null;
        }
        return jdbc.sql("""
                SELECT a.id, a.account_type
                FROM account_sessions s JOIN accounts a ON a.id = s.account_id
                WHERE s.token_hash = ? AND s.expires_at > CURRENT_TIMESTAMP
                """).param(hashToken(token)).query((row, index) -> new AuthController.Account(
                        row.getObject("id", UUID.class),
                        AuthController.AccountType.valueOf(row.getString("account_type"))))
                .optional().orElse(null);
    }

    boolean revoke(String token) {
        return jdbc.sql("DELETE FROM account_sessions WHERE token_hash = ? AND expires_at > CURRENT_TIMESTAMP")
                .param(hashToken(token)).update() == 1;
    }

    private static byte[] hashToken(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private record StoredAccount(UUID id, String passwordHash, AuthController.AccountType type) {}
}

