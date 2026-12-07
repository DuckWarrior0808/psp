package lt.vu.glamm.server;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@Profile("postgres")
class AdminBootstrap implements ApplicationRunner {
    private final JdbcClient jdbc;
    private final AuthService auth;
    private final String email;
    private final String password;

    AdminBootstrap(JdbcClient jdbc, AuthService auth,
                   @Value("${glamm.admin.email:}") String email,
                   @Value("${glamm.admin.password:}") String password) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.email = email.strip();
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email.isEmpty() && password.isEmpty()) {
            return;
        }
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") || password.length() < 12 || password.length() > 128) {
            throw new IllegalStateException("Set a valid administrator email and a password of 12 to 128 characters.");
        }
        var account = auth.register(email, password, AuthController.AccountType.ADMIN, "Administrator");
        if (account == null) {
            String type = jdbc.sql("SELECT account_type FROM accounts WHERE lower(email) = lower(?)")
                    .param(email).query(String.class).single();
            if (!"ADMIN".equals(type)) {
                throw new IllegalStateException("Administrator email belongs to an existing non-admin account.");
            }
        }
    }
}

