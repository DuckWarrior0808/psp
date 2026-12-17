package lt.vu.glamm.server;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Keeps the latest trade prices of Coinbase products from the public Advanced Trade WebSocket.
 * The public market data channels need no API key.
 */
final class CoinbaseTicker implements AutoCloseable {
    static final URI PUBLIC_ENDPOINT = URI.create("wss://advanced-trade-ws.coinbase.com");
    private static final Logger LOG = LoggerFactory.getLogger(CoinbaseTicker.class);
    private static final Pattern PRODUCT = Pattern.compile("[A-Z0-9]{2,10}-[A-Z0-9]{2,10}");
    // ticker_batch sends the latest price every 5 seconds when it changes; treat a quiet minute as an outage.
    private static final Duration STALE_AFTER = Duration.ofSeconds(60);
    private static final Duration RETRY_AFTER = Duration.ofSeconds(15);
    private static final int MAX_MESSAGE_LENGTH = 1_000_000;

    private final URI endpoint;
    private final List<String> products;
    private final ObjectMapper json;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Quote> latest = new ConcurrentHashMap<>();
    private WebSocket socket;
    private boolean connecting;
    private Instant nextAttempt = Instant.MIN;

    CoinbaseTicker(URI endpoint, List<String> products, ObjectMapper json, Clock clock) {
        if (products.isEmpty() || products.stream().anyMatch(product -> !PRODUCT.matcher(product).matches())) {
            throw new IllegalArgumentException("Use Coinbase product IDs such as BTC-EUR for reference products.");
        }
        this.endpoint = endpoint;
        this.products = List.copyOf(products);
        this.json = json;
        this.clock = clock;
    }

    List<String> products() {
        return products;
    }

    /** The latest price, or empty until one arrives and whenever none has arrived for a minute. */
    Optional<BigDecimal> price(String product) {
        var quote = latest.get(product);
        if (quote == null || clock.instant().isAfter(quote.receivedAt().plus(STALE_AFTER))) {
            return Optional.empty();
        }
        return Optional.of(quote.price());
    }

    /** Opens the connection if it is closed. Failed attempts are retried at most every 15 seconds. */
    synchronized void ensureConnected() {
        var now = clock.instant();
        if (connecting || (socket != null && !socket.isInputClosed()) || now.isBefore(nextAttempt)) {
            return;
        }
        connecting = true;
        nextAttempt = now.plus(RETRY_AFTER);
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                .buildAsync(endpoint, new Listener())
                .whenComplete(this::connected);
    }

    private synchronized void connected(WebSocket opened, Throwable failure) {
        connecting = false;
        if (failure != null) {
            LOG.warn("Could not connect to Coinbase for {}: {}", products, failure.getClass().getSimpleName());
            return;
        }
        socket = opened;
        // Coinbase disconnects a client that has not subscribed within 5 seconds. Heartbeats keep a quiet product's
        // connection open, since most channels close after 60 to 90 seconds without updates.
        opened.sendText(subscription("ticker_batch"), true)
                .thenCompose(ready -> ready.sendText(subscription("heartbeats"), true))
                .whenComplete((ready, error) -> {
                    if (error == null) {
                        LOG.info("Following Coinbase {} for simulator reference prices", products);
                    } else {
                        LOG.warn("Could not subscribe to Coinbase {}: {}", products, error.getClass().getSimpleName());
                        opened.abort();
                    }
                });
    }

    String subscription(String channel) {
        return json.writeValueAsString("heartbeats".equals(channel)
                ? Map.of("type", "subscribe", "channel", channel)
                : Map.of("type", "subscribe", "channel", channel, "product_ids", products));
    }

    void accept(String message) {
        try {
            var now = clock.instant();
            parsePrices(json.readTree(message)).forEach((product, price) -> {
                if (products.contains(product)) {
                    latest.put(product, new Quote(price, now));
                }
            });
        } catch (JacksonException | NumberFormatException invalid) {
            LOG.debug("Ignored an unreadable Coinbase message", invalid);
        }
    }

    static Map<String, BigDecimal> parsePrices(JsonNode message) {
        var prices = new HashMap<String, BigDecimal>();
        String channel = text(message.path("channel"));
        if (!"ticker_batch".equals(channel) && !"ticker".equals(channel)) {
            return prices;
        }
        for (var event : message.path("events")) {
            for (var ticker : event.path("tickers")) {
                String product = text(ticker.path("product_id"));
                String value = text(ticker.path("price"));
                if (product != null && value != null) {
                    var price = new BigDecimal(value);
                    if (price.signum() > 0) {
                        prices.put(product, price);
                    }
                }
            }
        }
        return prices;
    }

    private static String text(JsonNode node) {
        return node.isString() ? node.stringValue() : null;
    }

    @Override
    public synchronized void close() {
        if (socket != null) {
            socket.abort();
        }
        http.shutdownNow();
    }

    private final class Listener implements WebSocket.Listener {
        private final StringBuilder fragments = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            fragments.append(data);
            if (fragments.length() > MAX_MESSAGE_LENGTH) {
                fragments.setLength(0);
                webSocket.abort();
                return null;
            }
            if (last) {
                accept(fragments.toString());
                fragments.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            LOG.info("Coinbase closed the reference price feed with code {}", statusCode);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            LOG.warn("Coinbase reference price feed failed: {}", error.getClass().getSimpleName());
        }
    }

    private record Quote(BigDecimal price, Instant receivedAt) {}
}
