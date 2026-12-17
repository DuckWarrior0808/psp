package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.net.URI;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
    private static final Logger LOG = LoggerFactory.getLogger(MarketSimulator.class);
    private static final String SYMBOL = "SIMEX";
    // With a reference product, SIMEX orders are placed within 0.25% of the followed price and repriced beyond 0.5%.
    private static final double REFERENCE_SPREAD = 0.0025;
    private static final BigDecimal MAX_DRIFT = new BigDecimal("0.005");
    // Listed company shares swing harder: orders within 1.5% of the target, repriced beyond 3%.
    private static final double LISTING_SPREAD = 0.015;
    private static final BigDecimal LISTING_MAX_DRIFT = new BigDecimal("0.03");
    private static final BigDecimal MIN_MULTIPLIER = new BigDecimal("0.02");
    private static final BigDecimal MAX_MULTIPLIER = new BigDecimal("50");
    // Every simulated trade moves cash away from a simulated trader, so refill the traders when they run low.
    private static final BigDecimal REFILL_BELOW = new BigDecimal("100000");
    private static final BigDecimal REFILL = new BigDecimal("1000000");

    private final JdbcClient jdbc;
    private final AuthService auth;
    private final InstrumentService instruments;
    private final CashService cash;
    private final OrderService orders;
    private final CoinbaseTicker reference;
    private final String simexProduct;
    private final List<String> listingProducts;
    private final int leverage;
    private BigDecimal anchor;
    private UUID stock;
    private AuthController.Account issuer;
    private AuthController.Account buyer;
    private AuthController.Account maker;
    private long nextTick;

    MarketSimulator(JdbcClient jdbc, AuthService auth, InstrumentService instruments, CashService cash, OrderService orders,
                    ObjectMapper json, @Value("${glamm.simulator.reference.product:}") String referenceProduct,
                    @Value("${glamm.simulator.reference.products:BTC-USD,ETH-USD,SOL-USD,XRP-USD,DOGE-USD,ADA-USD,LTC-USD,LINK-USD}")
                    String listingProducts,
                    @Value("${glamm.simulator.reference.leverage:40}") int leverage,
                    @Value("${glamm.simulator.reference.url:wss://advanced-trade-ws.coinbase.com}") URI referenceUrl) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.instruments = instruments;
        this.cash = cash;
        this.orders = orders;
        if (leverage < 1 || leverage > 100) {
            throw new IllegalArgumentException("The simulator reference leverage must be between 1 and 100.");
        }
        this.leverage = leverage;
        this.simexProduct = referenceProduct.strip();
        this.listingProducts = Arrays.stream(listingProducts.split(",")).map(String::strip)
                .filter(product -> !product.isEmpty()).toList();
        if (simexProduct.isEmpty()) {
            reference = null;
        } else {
            var products = new LinkedHashSet<String>();
            products.add(simexProduct);
            products.addAll(this.listingProducts);
            reference = new CoinbaseTicker(referenceUrl, List.copyOf(products), json, Clock.systemUTC());
        }
    }

    @Scheduled(fixedDelay = 3000)
    void tick() {
        if (reference != null) {
            reference.ensureConnected();
        }
        if (stock == null) {
            initialize();
        }
        refill(buyer);
        refill(maker);
        if (reference != null && !listingProducts.isEmpty()) {
            tradeListings();
        }

        long now = System.nanoTime();
        if (nextTick != 0 && now - nextTick < 0) {
            return;
        }
        var random = ThreadLocalRandom.current();
        nextTick = now + java.time.Duration.ofSeconds(random.nextLong(4, 13)).toNanos();
        tradeSimex(random);
    }

    private void tradeSimex(ThreadLocalRandom random) {
        var actor = random.nextBoolean() ? issuer : buyer;
        boolean buy = actor == buyer;
        var last = lastPrice(stock);
        var center = followReference(last == null ? BigDecimal.TEN : last);
        var existing = openOrders(actor, stock);
        if (center != null) {
            cancelDrifted(actor, existing, center, MAX_DRIFT);
        }
        if (existing.size() >= 12) {
            orders.cancel(actor.id(), existing.getFirst().id());
        }

        var base = last == null ? BigDecimal.TEN : last;
        var price = round(center == null
                ? base.multiply(BigDecimal.valueOf(random.nextDouble(0.95, 1.05)))
                : center.multiply(BigDecimal.valueOf(random.nextDouble(1 - REFERENCE_SPREAD, 1 + REFERENCE_SPREAD))));
        submit(actor, stock, buy, BigDecimal.valueOf(random.nextLong(1, 21)), price);
    }

    /**
     * Returns the price SIMEX should trade around, or null to fall back to a random walk. SIMEX follows the
     * reference product's percentage moves: the first fresh reference price is anchored to the last SIMEX trade,
     * so the price continues smoothly after a restart or an outage of the feed.
     */
    private BigDecimal followReference(BigDecimal last) {
        var current = reference == null ? null : reference.price(simexProduct).orElse(null);
        if (current == null) {
            anchor = null;
            return null;
        }
        if (anchor == null) {
            anchor = last.divide(current, 16, RoundingMode.HALF_UP);
        }
        return current.multiply(anchor);
    }

    /**
     * Gives every company listing a random Coinbase product and trades it with two simulated traders. The listing's
     * target price is its offering price times the product's price change since the listing, raised to the leverage,
     * so a 1% crypto move becomes roughly a 50% share move.
     */
    private void tradeListings() {
        var unlinked = jdbc.sql("""
                SELECT i.id FROM instruments i JOIN accounts a ON a.id = i.issuer_id
                WHERE i.reference_product IS NULL AND NOT a.system_account
                """).query(UUID.class).list();
        var random = ThreadLocalRandom.current();
        for (var id : unlinked) {
            jdbc.sql("UPDATE instruments SET reference_product = ? WHERE id = ? AND reference_product IS NULL")
                    .params(listingProducts.get(random.nextInt(listingProducts.size())), id).update();
        }

        var listings = jdbc.sql("""
                SELECT i.id, i.currency, i.initial_share_quantity, i.reference_product, i.reference_start_price,
                       COALESCE(i.initial_price, (SELECT price FROM trades t WHERE t.instrument_id = i.id ORDER BY t.id LIMIT 1), 10)
                           AS offering_price
                FROM instruments i JOIN accounts a ON a.id = i.issuer_id
                WHERE i.reference_product IS NOT NULL AND NOT a.system_account
                ORDER BY i.symbol LIMIT 50
                """).query((row, index) -> new Listing(row.getObject("id", UUID.class), row.getString("currency"),
                        row.getLong("initial_share_quantity"), row.getString("reference_product"),
                        row.getBigDecimal("reference_start_price"), row.getBigDecimal("offering_price"))).list();
        for (var listing : listings) {
            try {
                tradeListing(listing, random);
            } catch (RuntimeException failure) {
                LOG.warn("Simulated trading failed for instrument {}", listing.id(), failure);
            }
        }
    }

    private void tradeListing(Listing listing, ThreadLocalRandom random) {
        var current = reference.price(listing.product()).orElse(null);
        if (current == null || random.nextDouble() > 0.7) {
            return;
        }
        var start = listing.startPrice();
        if (start == null) {
            jdbc.sql("UPDATE instruments SET reference_start_price = ? WHERE id = ? AND reference_start_price IS NULL")
                    .params(current, listing.id()).update();
            start = current;
        }
        var target = listingTarget(listing.offeringPrice(), start, current, leverage);
        refill(buyer, listing.currency());
        refill(maker, listing.currency());

        var actor = random.nextBoolean() ? buyer : maker;
        var existing = openOrders(actor, listing.id());
        cancelDrifted(actor, existing, target, LISTING_MAX_DRIFT);
        if (existing.size() >= 8) {
            orders.cancel(actor.id(), existing.getFirst().id());
        }

        long maxOrder = Math.max(5, listing.shares() / 100);
        long held = heldShares(actor, listing.id());
        var low = target.multiply(BigDecimal.valueOf(1 - LISTING_SPREAD));
        var high = target.multiply(BigDecimal.valueOf(1 + LISTING_SPREAD));
        var cheapAsk = bestOpposite(actor, listing.id(), "SELL");
        var richBid = bestOpposite(actor, listing.id(), "BUY");

        if (cheapAsk != null && cheapAsk.price().compareTo(low) < 0) {
            // Offers below the target, such as the original offering after a rally, are bought up quickly.
            long quantity = Math.min(cheapAsk.quantity(), Math.max(maxOrder, listing.shares() / 20));
            submit(actor, listing.id(), true, BigDecimal.valueOf(Math.max(1, quantity)), round(target));
        } else if (richBid != null && richBid.price().compareTo(high) > 0 && held >= 1) {
            // Bids above the target are sold into with the shares the simulated trader holds.
            submit(actor, listing.id(), false, BigDecimal.valueOf(Math.min(held, Math.min(richBid.quantity(), maxOrder))),
                    round(target));
        } else {
            boolean sell = held >= 1 && random.nextBoolean();
            long quantity = random.nextLong(1, maxOrder + 1);
            var price = target.multiply(BigDecimal.valueOf(random.nextDouble(1 - LISTING_SPREAD, 1 + LISTING_SPREAD)));
            if (!sell && held < 1 && cheapAsk != null && cheapAsk.price().compareTo(target.multiply(new BigDecimal("3"))) <= 0) {
                // Without shares to sell, take the cheapest offer so both simulated traders hold some inventory.
                price = price.max(cheapAsk.price());
            }
            submit(actor, listing.id(), !sell, BigDecimal.valueOf(sell ? Math.min(held, quantity) : quantity), round(price));
        }
    }

    static BigDecimal listingTarget(BigDecimal offeringPrice, BigDecimal startReference, BigDecimal currentReference,
                                    int leverage) {
        var change = currentReference.divide(startReference, MathContext.DECIMAL64);
        var multiplier = change.pow(leverage, MathContext.DECIMAL64).max(MIN_MULTIPLIER).min(MAX_MULTIPLIER);
        return offeringPrice.multiply(multiplier);
    }

    static boolean drifted(BigDecimal price, BigDecimal center) {
        return drifted(price, center, MAX_DRIFT);
    }

    static boolean drifted(BigDecimal price, BigDecimal center, BigDecimal tolerance) {
        return price.subtract(center).abs().compareTo(center.multiply(tolerance)) > 0;
    }

    static BigDecimal round(BigDecimal price) {
        var scale = price.compareTo(BigDecimal.ONE) >= 0 ? 2 : 4;
        return price.setScale(scale, RoundingMode.HALF_UP).max(new BigDecimal("0.0001"));
    }

    private void cancelDrifted(AuthController.Account actor, List<OpenOrder> existing, BigDecimal center, BigDecimal tolerance) {
        for (var order : List.copyOf(existing)) {
            if (drifted(order.price(), center, tolerance)) {
                orders.cancel(actor.id(), order.id());
                existing.remove(order);
            }
        }
    }

    private List<OpenOrder> openOrders(AuthController.Account actor, UUID instrument) {
        return new ArrayList<>(jdbc.sql("""
                SELECT id, limit_price FROM exchange_orders WHERE trader_id = ? AND instrument_id = ? AND status = 'OPEN'
                ORDER BY priority
                """).params(actor.id(), instrument).query((row, index) ->
                        new OpenOrder(row.getObject("id", UUID.class), row.getBigDecimal("limit_price"))).list());
    }

    private Offer bestOpposite(AuthController.Account actor, UUID instrument, String side) {
        return jdbc.sql("""
                SELECT limit_price, floor(quantity - filled_quantity)::bigint AS remaining FROM exchange_orders
                WHERE instrument_id = ? AND side = ? AND status = 'OPEN' AND trader_id <> ? AND expires_at > CURRENT_TIMESTAMP
                ORDER BY limit_price %s, priority LIMIT 1
                """.formatted("SELL".equals(side) ? "ASC" : "DESC"))
                .params(instrument, side, actor.id())
                .query((row, index) -> new Offer(row.getBigDecimal("limit_price"), row.getLong("remaining")))
                .optional().filter(offer -> offer.quantity() > 0).orElse(null);
    }

    private long heldShares(AuthController.Account actor, UUID instrument) {
        return jdbc.sql("SELECT floor(available)::bigint FROM share_balances WHERE account_id = ? AND instrument_id = ?")
                .params(actor.id(), instrument).query(Long.class).optional().orElse(0L);
    }

    private BigDecimal lastPrice(UUID instrument) {
        return jdbc.sql("SELECT price FROM trades WHERE instrument_id = ? ORDER BY id DESC LIMIT 1")
                .param(instrument).query(BigDecimal.class).optional().orElse(null);
    }

    private void submit(AuthController.Account actor, UUID instrument, boolean buy, BigDecimal quantity, BigDecimal price) {
        if (quantity.signum() <= 0) {
            return;
        }
        var request = new OrderController.Submission(instrument, buy ? OrderController.Side.BUY : OrderController.Side.SELL,
                OrderController.Type.LIMIT, quantity, price.toPlainString(), 1, null, null);
        orders.submit(actor, request, price, null);
    }

    private void refill(AuthController.Account account) {
        refill(account, "EUR");
    }

    private void refill(AuthController.Account account, String currency) {
        cash.refillSimulationBalance(account.id(), currency, REFILL_BELOW, REFILL);
    }

    private void initialize() {
        issuer = account("simulator-issuer@glamm.invalid", AuthController.AccountType.COMPANY);
        buyer = account("simulator-buyer@glamm.invalid", AuthController.AccountType.TRADER);
        maker = account("simulator-maker@glamm.invalid", AuthController.AccountType.TRADER);
        cash.seedSimulationBalance(buyer.id(), new BigDecimal("10000"));
        cash.seedSimulationBalance(maker.id(), new BigDecimal("10000"));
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

    @Override
    public void destroy() {
        if (reference != null) {
            reference.close();
        }
    }

    private record OpenOrder(UUID id, BigDecimal price) {}
    private record Offer(BigDecimal price, long quantity) {}
    private record Listing(UUID id, String currency, long shares, String product, BigDecimal startPrice,
                           BigDecimal offeringPrice) {}
}
