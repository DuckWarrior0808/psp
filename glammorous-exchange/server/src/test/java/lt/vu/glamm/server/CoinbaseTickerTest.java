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
import java.util.List;
import java.util.Map;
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
    void readsThePricesInATickerBatch() {
        assertEquals(Map.of("BTC-EUR", new BigDecimal("84231.17"), "ETH-EUR", new BigDecimal("3120.55")),
                CoinbaseTicker.parsePrices(json.readTree(BATCH)));
    }

    @Test
    void ignoresHeartbeatsSubscriptionsAndInvalidPrices() {
        assertEquals(Map.of(), CoinbaseTicker.parsePrices(json.readTree("""
                {"channel":"heartbeats","events":[{"current_time":"2026-12-17T20:30:37Z","heartbeat_counter":3}]}
                """)));
        assertEquals(Map.of(), CoinbaseTicker.parsePrices(json.readTree("""
                {"channel":"subscriptions","events":[{"subscriptions":{"ticker_batch":["BTC-EUR"]}}]}
                """)));
        assertEquals(Map.of(), CoinbaseTicker.parsePrices(json.readTree("""
                {"channel":"ticker","events":[{"type":"update","tickers":[{"product_id":"BTC-EUR","price":"0"}]}]}
                """)));
        assertEquals(Map.of(), CoinbaseTicker.parsePrices(json.readTree("""
                {"channel":"ticker","events":[{"type":"update","tickers":[{"product_id":"BTC-EUR","price":12}]}]}
                """)));
    }

    @Test
    void keepsOnlyFollowedProductsAndForgetsQuietOnes() {
        var clock = new MutableClock(Instant.parse("2026-12-17T20:30:00Z"));
        try (var ticker = new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, List.of("BTC-EUR"), json, clock)) {
            assertTrue(ticker.price("BTC-EUR").isEmpty());
            ticker.accept("not json");
            ticker.accept(BATCH);
            assertEquals(Optional.of(new BigDecimal("84231.17")), ticker.price("BTC-EUR"));
            assertEquals(Optional.empty(), ticker.price("ETH-EUR"));

            clock.advance(Duration.ofSeconds(60));
            assertTrue(ticker.price("BTC-EUR").isPresent());
            clock.advance(Duration.ofSeconds(1));
            assertTrue(ticker.price("BTC-EUR").isEmpty());
        }
    }

    @Test
    void subscribesToTickerBatchesAndHeartbeats() {
        try (var ticker = new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, List.of("BTC-EUR", "DOGE-EUR"), json,
                Clock.systemUTC())) {
            assertEquals(json.readTree("""
                    {"type":"subscribe","channel":"ticker_batch","product_ids":["BTC-EUR","DOGE-EUR"]}
                    """), json.readTree(ticker.subscription("ticker_batch")));
            assertEquals(json.readTree("""
                    {"type":"subscribe","channel":"heartbeats"}
                    """), json.readTree(ticker.subscription("heartbeats")));
        }
    }

    @Test
    void rejectsSomethingThatIsNotAProductId() {
        assertThrows(IllegalArgumentException.class,
                () -> new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, List.of("BTC-EUR", "btc eur"), json, Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> new CoinbaseTicker(CoinbaseTicker.PUBLIC_ENDPOINT, List.of(), json, Clock.systemUTC()));
    }

    @Test
    void repricesSimexOrdersMoreThanHalfAPercentFromTheFollowedPrice() {
        var center = new BigDecimal("10.00");
        assertFalse(MarketSimulator.drifted(new BigDecimal("10.05"), center));
        assertFalse(MarketSimulator.drifted(new BigDecimal("9.95"), center));
        assertTrue(MarketSimulator.drifted(new BigDecimal("10.06"), center));
        assertTrue(MarketSimulator.drifted(new BigDecimal("9.94"), center));
    }

    @Test
    void amplifiesTheReferenceMoveForListings() {
        var offering = new BigDecimal("10");
        var start = new BigDecimal("100");
        assertEquals(0, new BigDecimal("10").compareTo(MarketSimulator.listingTarget(offering, start, start, 20)));
        // A 1% rise becomes 1.01^20, about 22%.
        assertEquals(new BigDecimal("12.20"),
                MarketSimulator.round(MarketSimulator.listingTarget(offering, start, new BigDecimal("101"), 20)));
        assertEquals(new BigDecimal("8.18"),
                MarketSimulator.round(MarketSimulator.listingTarget(offering, start, new BigDecimal("99"), 20)));
        // Extreme moves stay between 2% and 50 times the offering price.
        assertEquals(0, new BigDecimal("0.2").compareTo(MarketSimulator.listingTarget(offering, start, new BigDecimal("50"), 20)));
        assertEquals(0, new BigDecimal("500").compareTo(MarketSimulator.listingTarget(offering, start, new BigDecimal("200"), 20)));
    }

    @Test
    void roundsSmallPricesToFourDecimals() {
        assertEquals(new BigDecimal("12.35"), MarketSimulator.round(new BigDecimal("12.3456")));
        assertEquals(new BigDecimal("0.1235"), MarketSimulator.round(new BigDecimal("0.123456")));
        assertEquals(new BigDecimal("0.0001"), MarketSimulator.round(new BigDecimal("0.00001")));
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
