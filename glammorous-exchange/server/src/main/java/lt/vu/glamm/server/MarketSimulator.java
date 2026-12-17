package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@Profile("postgres")
@ConditionalOnProperty(name = "glamm.simulator.enabled", havingValue = "true")
class MarketSimulator implements DisposableBean {
    private static final String SYMBOL = "SIMEX";
    // With a reference product, orders are placed within 0.25% of the followed price and repriced beyond 0.5%.
    private static final double REFERENCE_SPREAD = 0.0025;
    private static final BigDecimal MAX_DRIFT = new BigDecimal("0.005");
    // Every simulated trade moves cash from the simulated buyer to the issuer, so refill the buyer when it runs low.
    private static final BigDecimal BUYER_REFILL_BELOW = new BigDecimal("1000");
    private static final BigDecimal BUYER_REFILL = new BigDecimal("10000");
    private final JdbcClient jdbc;
    private final AuthService auth;
    private final InstrumentService instruments;
    private final CashService cash;
    private final OrderService orders;
    private final CoinbaseTicker reference;
    private BigDecimal anchor;
    private UUID stock;
    private AuthController.Account issuer;
    private AuthController.Account buyer;
    private long nextTick;

    MarketSimulator(JdbcClient jdbc, AuthService auth, InstrumentService instruments, CashService cash, OrderService orders,
                    ObjectMapper json, @Value("${glamm.simulator.reference.product:}") String referenceProduct,
                    @Value("${glamm.simulator.reference.url:wss://advanced-trade-ws.coinbase.com}") URI referenceUrl) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.instruments = instruments;
        this.cash = cash;
        this.orders = orders;
        this.reference = referenceProduct.isBlank() ? null
                : new CoinbaseTicker(referenceUrl, referenceProduct.strip(), json, Clock.systemUTC());
    }

    @Scheduled(fixedDelay = 3000)
    void tick() {
        if (reference != null) {
            reference.ensureConnected();
        }
        long now = System.nanoTime();
        if (nextTick != 0 && now - nextTick < 0) {
            return;
        }
        var random = ThreadLocalRandom.current();
        nextTick = now + java.time.Duration.ofSeconds(random.nextLong(4, 13)).toNanos();
        if (stock == null) {
            initialize();
        }
        cash.refillSimulationBalance(buyer.id(), BUYER_REFILL_BELOW, BUYER_REFILL);

        var actor = random.nextBoolean() ? issuer : buyer;
        boolean buy = actor == buyer;
        var last = jdbc.sql("SELECT price FROM trades WHERE instrument_id = ? ORDER BY id DESC LIMIT 1")
                .param(stock).query(BigDecimal.class).optional().orElse(BigDecimal.TEN);
        var center = followReference(last);

        var existing = new ArrayList<>(jdbc.sql("""
                SELECT id, limit_price FROM exchange_orders WHERE trader_id = ? AND instrument_id = ? AND status = 'OPEN'
                ORDER BY priority
                """).params(actor.id(), stock).query((row, index) ->
                        new OpenOrder(row.getObject("id", UUID.class), row.getBigDecimal("limit_price"))).list());
        if (center != null) {
            for (var order : List.copyOf(existing)) {
                if (drifted(order.price(), center)) {
                    orders.cancel(actor.id(), order.id());
                    existing.remove(order);
                }
            }
        }
        if (existing.size() >= 12) {
            orders.cancel(actor.id(), existing.getFirst().id());
        }

        var price = (center == null
                ? last.multiply(BigDecimal.valueOf(random.nextDouble(0.95, 1.05)))
                : center.multiply(BigDecimal.valueOf(random.nextDouble(1 - REFERENCE_SPREAD, 1 + REFERENCE_SPREAD))))
                .setScale(2, RoundingMode.HALF_UP).max(new BigDecimal("0.01"));
        var request = new OrderController.Submission(stock, buy ? OrderController.Side.BUY : OrderController.Side.SELL,
                OrderController.Type.LIMIT, BigDecimal.valueOf(random.nextLong(1, 21)), price.toPlainString(), 1, null, null);
        orders.submit(actor, request, price, null);
    }

    /**
     * Returns the price SIMEX should trade around, or null to fall back to a random walk. SIMEX follows the
     * reference product's percentage moves: the first fresh reference price is anchored to the last SIMEX trade,
     * so the price continues smoothly after a restart or an outage of the feed.
     */
    private BigDecimal followReference(BigDecimal last) {
        var current = reference == null ? null : reference.price().orElse(null);
        if (current == null) {
            anchor = null;
            return null;
        }
        if (anchor == null) {
            anchor = last.divide(current, 16, RoundingMode.HALF_UP);
        }
        return current.multiply(anchor);
    }

    static boolean drifted(BigDecimal price, BigDecimal center) {
        return price.subtract(center).abs().compareTo(center.multiply(MAX_DRIFT)) > 0;
    }

    @Override
    public void destroy() {
        if (reference != null) {
            reference.close();
        }
    }

    private record OpenOrder(UUID id, BigDecimal price) {}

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

