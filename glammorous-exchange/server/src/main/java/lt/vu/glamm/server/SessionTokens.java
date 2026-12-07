package lt.vu.glamm.server;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@Profile("postgres")
class SessionTokens {
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final String HEADER = encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
    private final JdbcClient jdbc;
    private volatile SecretKeySpec key;

    SessionTokens(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    String issue(UUID account, OffsetDateTime expiresAt) {
        long issuedAt = expiresAt.minusHours(8).toEpochSecond();
        String claims = """
                {"sub":"%s","iat":%d,"exp":%d,"jti":"%s"}
                """.formatted(account, issuedAt, expiresAt.toEpochSecond(), UUID.randomUUID()).strip();
        String unsigned = HEADER + "." + encode(claims);
        return unsigned + "." + ENCODER.encodeToString(sign(unsigned));
    }

    boolean validSignature(String token) {
        if (token.length() == 43 && token.indexOf('.') < 0) {
            // Existing opaque tokens remain revocable and expire in the sessions table.
            return true;
        }
        int end = token.lastIndexOf('.');
        if (!token.startsWith(HEADER + ".") || end <= HEADER.length() + 1) {
            return false;
        }
        try {
            return MessageDigest.isEqual(sign(token.substring(0, end)), DECODER.decode(token.substring(end + 1)));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private byte[] sign(String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(signingKey());
            return mac.doFinal(value.getBytes(US_ASCII));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Could not sign session token", error);
        }
    }

    private synchronized SecretKeySpec signingKey() {
        if (key == null) {
            byte[] secret = jdbc.sql("SELECT secret FROM session_signing_key WHERE singleton")
                    .query((row, index) -> row.getBytes("secret")).single();
            key = new SecretKeySpec(secret, "HmacSHA256");
        }
        return key;
    }

    private static String encode(String text) {
        return ENCODER.encodeToString(text.getBytes(US_ASCII));
    }
}

