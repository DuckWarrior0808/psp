package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("postgres")
@ConditionalOnProperty(name = "glamm.simulator.enabled", havingValue = "true")
class MarketSimulator {
    private static final String SYMBOL = "SIMEX";
    private final JdbcClient jdbc;
    private final AuthService auth;
    private final InstrumentService instruments;
    private final CashService cash;
    private final OrderService orders;
    private UUID stock;
    private AuthController.Account issuer;
    private AuthController.Account buyer;
    private long nextTick;

    MarketSimulator(JdbcClient jdbc, AuthService auth, InstrumentService instruments, CashService cash, OrderService orders) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.instruments = instruments;
        this.cash = cash;
        this.orders = orders;
    }

    @Scheduled(fixedDelay = 3000)
    void tick() {
        long now = System.nanoTime();
        if (nextTick != 0 && now - nextTick < 0) {
            return;
        }
        var random = ThreadLocalRandom.current();
        nextTick = now + java.time.Duration.ofSeconds(random.nextLong(4, 13)).toNanos();
        if (stock == null) {
            initialize();
        }

        var actor = random.nextBoolean() ? issuer : buyer;
        boolean buy = actor == buyer;
        var existing = jdbc.sql("""
                SELECT id FROM exchange_orders WHERE trader_id = ? AND instrument_id = ? AND status = 'OPEN'
                ORDER BY priority
                """).params(actor.id(), stock).query(UUID.class).list();
        if (existing.size() >= 12) {
            orders.cancel(actor.id(), existing.getFirst());
        }

        var last = jdbc.sql("SELECT price FROM trades WHERE instrument_id = ? ORDER BY id DESC LIMIT 1")
                .param(stock).query(BigDecimal.class).optional().orElse(BigDecimal.TEN);
        var price = last.multiply(BigDecimal.valueOf(random.nextDouble(0.95, 1.05)))
                .setScale(2, RoundingMode.HALF_UP).max(new BigDecimal("0.01"));
        var request = new OrderController.Submission(stock, buy ? OrderController.Side.BUY : OrderController.Side.SELL,
                OrderController.Type.LIMIT, BigDecimal.valueOf(random.nextLong(1, 21)), price.toPlainString(), 1, null, null);
        orders.submit(actor, request, price, null);
    }

    private void initialize() {
        issuer = account("simulator-issuer@glamm.invalid", AuthController.AccountType.COMPANY);
        buyer = account("simulator-buyer@glamm.invalid", AuthController.AccountType.TRADER);
        cash.seedSimulationBalance(buyer.id(), new BigDecimal("10000"));
        var result = instruments.issue(issuer.id(),
                new InstrumentController.Issuance(SYMBOL, "Simulated market", "EUR", 10000L, "10"), "sim-initial-listing");
        if (result.id() == null) {
            throw new IllegalStateException("The simulator ticker is already in use.");
        }
        stock = result.id();
    }

    private AuthController.Account account(String email, AuthController.AccountType role) {
        var created = auth.createSystemAccount(email, role);
        if (created != null) {
            return created;
        }
        return jdbc.sql("SELECT id FROM accounts WHERE email = ? AND account_type = ? AND system_account")
                .params(email, role.name()).query(UUID.class).optional().map(id -> new AuthController.Account(id, role))
                .orElseThrow(() -> new IllegalStateException("The simulator account email is already in use."));
    }
}

