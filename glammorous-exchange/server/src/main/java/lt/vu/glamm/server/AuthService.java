package lt.vu.glamm.server;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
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
    private final SessionTokens tokens;

    AuthService(JdbcClient jdbc, SessionTokens tokens) {
        this.jdbc = jdbc;
        this.tokens = tokens;
    }

    AuthController.Account register(String email, String password, AuthController.AccountType accountType, String displayName) {
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO accounts (id, email, password_hash, account_type, display_name)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (lower(email)) DO NOTHING
                """).params(id, email, passwords.encode(password), accountType.name(), displayName).update();
        return inserted == 1 ? new AuthController.Account(id, accountType) : null;
    }

    AuthController.Account createSystemAccount(String email, AuthController.AccountType type) {
        var id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO accounts (id, email, password_hash, account_type, display_name, system_account)
                VALUES (?, ?, ?, ?, 'GLAMM Market Simulator', TRUE)
                ON CONFLICT (lower(email)) DO NOTHING
                """).params(id, email, dummyHash, type.name()).update();
        return inserted == 1 ? new AuthController.Account(id, type) : null;
    }

    AuthController.Session login(String email, String password) {
        var account = jdbc.sql("SELECT id, password_hash, account_type FROM accounts WHERE lower(email) = lower(?) AND NOT system_account")
                .param(email)
                .query((row, index) -> new StoredAccount(row.getObject("id", UUID.class), row.getString("password_hash"),
                        AuthController.AccountType.valueOf(row.getString("account_type"))))
                .optional().orElse(null);
        boolean matches = passwords.matches(password, account == null ? dummyHash : account.passwordHash());
        if (account == null || !matches) {
            return null;
        }

        var expiresAt = OffsetDateTime.now(ZoneOffset.UTC).plusHours(8).truncatedTo(ChronoUnit.SECONDS);
        String token = tokens.issue(account.id(), expiresAt);
        jdbc.sql("INSERT INTO account_sessions (token_hash, account_id, expires_at) VALUES (?, ?, ?)")
                .params(hashToken(token), account.id(), expiresAt).update();
        return new AuthController.Session(token, expiresAt, account.type());
    }

    AuthController.Account authenticate(String authorization) {
        String token = AuthController.bearerToken(authorization);
        if (token == null || !tokens.validSignature(token)) {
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
        return tokens.validSignature(token) && jdbc.sql("DELETE FROM account_sessions WHERE token_hash = ? AND expires_at > CURRENT_TIMESTAMP")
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

