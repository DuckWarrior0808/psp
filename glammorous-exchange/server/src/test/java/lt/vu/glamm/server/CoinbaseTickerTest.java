package lt.vu.glamm.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CoinbaseTickerTest {
    private static final String BATCH = """
            {"channel":"ticker_batch","client_id":"","timestamp":"2026-12-17T20:30:37.167Z","sequence_num":4,
             "events":[{"type":"update","tickers":[
                {"type":"ticker","product_id":"ETH-EUR","price":"3120.55"},
                {"type":"ticker","product_id":"BTC-EUR","price":"84231.17","volume_24_h":"1520.3"}]}]}
            """;
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void readsThePriceOfTheFollowedProduct() {
        assertEquals(Optional.of(new BigDecimal("84231.17")), CoinbaseTicker.parsePrice(json.readTree(BATCH), "BTC-EUR"));
        assertEquals(Optional.of(new BigDecimal("3120.55")), CoinbaseTicker.parsePrice(json.readTree(BATCH), "ETH-EUR"));
        assertEquals(Optional.empty(), CoinbaseTicker.parsePrice(json.readTree(BATCH), "SOL-EUR"));
    }

    @Test
    void ignoresHeartbeatsSubscriptionsAndInvalidPrices() {
        assertEquals(Optional.empty(), CoinbaseTicker.parsePrice(json.readTree("""
                {"channel":"heartbeats","events":[{"current_time":"2026-12-17T20:30:37Z","heartbeat_counter":3}]}
                """), "BTC-EUR"));
        assertEquals(Optional.empty(), CoinbaseTicker.parsePrice(json.readTree("""
                {"channel":"subscriptions","events":[{"subscriptions":{"ticker_batch":["BTC-EUR"]}}]}
                """), "BTC-EUR"));
        assertEquals(Optional.empty(), CoinbaseTicker.parsePrice(json.readTree("""
                {"channel":"ticker","events":[{"type":"update","tickers":[{"product_id":"BTC-EUR","price":"0"}]}]}
                """), "BTC-EUR"));
        assertEquals(Optional.empty(), CoinbaseTicker.parsePrice(json.readTree("""
                {"channel":"ticker","events":[{"type":"update","tickers":[{"product_id":"BTC-EUR","price":12}]}]}
                """), "BTC-EUR"));
    }

    @Test
    void forgetsThePriceWhenTheFeedGoesQuiet() {
        var clock = new MutableClock(Instant.parse("2026-12-17T20:30:00Z"));
        try (var ticker = new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, "BTC-EUR", json, clock)) {
            assertTrue(ticker.price().isEmpty());
            ticker.accept("not json");
            ticker.accept(BATCH);
            assertEquals(Optional.of(new BigDecimal("84231.17")), ticker.price());

            clock.advance(Duration.ofSeconds(60));
            assertTrue(ticker.price().isPresent());
            clock.advance(Duration.ofSeconds(1));
            assertTrue(ticker.price().isEmpty());
        }
    }

    @Test
    void subscribesToTickerBatchesAndHeartbeats() {
        try (var ticker = new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, "BTC-EUR", json, Clock.systemUTC())) {
            assertEquals(json.readTree("""
                    {"type":"subscribe","channel":"ticker_batch","product_ids":["BTC-EUR"]}
                    """), json.readTree(ticker.subscription("ticker_batch")));
            assertEquals(json.readTree("""
                    {"type":"subscribe","channel":"heartbeats"}
                    """), json.readTree(ticker.subscription("heartbeats")));
        }
    }

    @Test
    void rejectsSomethingThatIsNotAProductId() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, "btc eur", json, Clock.systemUTC()));
    }

    @Test
    void repricesOrdersMoreThanHalfAPercentFromTheFollowedPrice() {
        var center = new BigDecimal("10.00");
        assertFalse(MarketSimulator.drifted(new BigDecimal("10.05"), center));
        assertFalse(MarketSimulator.drifted(new BigDecimal("9.95"), center));
        assertTrue(MarketSimulator.drifted(new BigDecimal("10.06"), center));
        assertTrue(MarketSimulator.drifted(new BigDecimal("9.94"), center));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
