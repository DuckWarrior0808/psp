package lt.vu.glamm.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.regex.Pattern;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

class AccountMigrationTest {
    @Test
    void createsAccountsAndEnforcesCaseInsensitiveEmailUniqueness() throws Exception {
        try (var postgres = EmbeddedPostgres.start();
             var context = new SpringApplicationBuilder(ServerApplication.class)
                     .web(WebApplicationType.SERVLET)
                     .profiles("postgres")
                     .run("--GLAMM_DB_URL=" + postgres.getJdbcUrl("postgres", "postgres"),
                          "--GLAMM_DB_USER=postgres", "--GLAMM_DB_PASSWORD=", "--server.port=0", "--glamm.fx.eur-usd=1.25")) {
            var database = context.getBean(DataSource.class);
            var flyway = context.getBean(Flyway.class);
            assertEquals("17", flyway.info().current().getVersion().getVersion());
            assertEquals(0, flyway.migrate().migrationsExecuted);

            try (var connection = database.getConnection();
                 var insert = connection.prepareStatement("""
                     INSERT INTO accounts (id, email, password_hash, account_type, display_name)
                     VALUES (gen_random_uuid(), ?, 'test-hash', ?, 'Test account')
                     """)) {
                insert.setString(1, "Trader@example.test");
                insert.setString(2, "TRADER");
                assertEquals(1, insert.executeUpdate());

                insert.setString(1, "trader@example.test");
                assertEquals("23505", assertThrows(SQLException.class, insert::executeUpdate).getSQLState());

                insert.setString(1, "company@example.test");
                insert.setString(2, "INVALID");
                assertEquals("23514", assertThrows(SQLException.class, insert::executeUpdate).getSQLState());
            }
            verifyAccountApi(((WebServerApplicationContext) context).getWebServer().getPort(), database);
        }
    }

    private static void verifyAccountApi(int port, DataSource database) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var root = URI.create("http://localhost:" + port + "/api/v1/");
            var accounts = root.resolve("accounts");
            var sessions = root.resolve("sessions");
            String credentials = """
                    {"email":"new@example.test","password":"testing-password-123"}
                    """;
            String registration = credentials.replace("}", ",\"accountType\":\"COMPANY\",\"displayName\":\"Test Company\"}");
            assertEquals(201, post(client, accounts, registration).statusCode());
            assertEquals(409, post(client, accounts, registration.replace("new@", "NEW@")).statusCode());
            assertEquals(401, post(client, sessions, credentials.replace("123", "456")).statusCode());

            var login = post(client, sessions, credentials.replace("new@", "NEW@"));
            assertEquals(201, login.statusCode(), login.body());
            assertEquals("COMPANY", new tools.jackson.databind.ObjectMapper().readTree(login.body()).get("accountType").stringValue());
            assertEquals("no-store", login.headers().firstValue("Cache-Control").orElseThrow());

            var token = Pattern.compile("\"token\"\\s*:\\s*\"([A-Za-z0-9_.-]+)\"").matcher(login.body());
            if (!token.find()) {
                throw new AssertionError("Login response did not contain a valid bearer token");
            }
            assertEquals(3, token.group(1).split("\\.").length);
            var modified = token.group(1).substring(0, token.group(1).length() - 3) + "xyz";
            assertEquals(401, fetch(client, root.resolve("portfolio"), modified).statusCode());
            verifyInstrumentApi(client, root, token.group(1), credentials, database);
            verifyOrderBook(client, root, token.group(1), database);
            verifyCurrency(client, root, token.group(1));
            var logout = HttpRequest.newBuilder(root.resolve("sessions/current"))
                    .header("Authorization", "Bearer " + token.group(1)).DELETE().build();
            assertEquals(204, client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static void verifyInstrumentApi(HttpClient client, URI root, String companyToken, String credentials, DataSource database)
            throws Exception {
        var url = root.resolve("instruments");
        String issue = """
                {"symbol":"acme","companyName":"Acme","currency":"EUR","initialShareQuantity":1000,"initialPrice":"20"}
                """;
        var anonymous = HttpRequest.newBuilder(url).GET().build();
        assertEquals(401, client.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode());

        String trader = credentials.replace("new@", "trader2@");
        assertEquals(201, post(client, root.resolve("accounts"),
                trader.replace("}", ",\"accountType\":\"TRADER\",\"displayName\":\"Test Trader\"}")).statusCode());
        var login = post(client, root.resolve("sessions"), trader);
        assertEquals("TRADER", new tools.jackson.databind.ObjectMapper().readTree(login.body()).get("accountType").stringValue());
        var token = Pattern.compile("\"token\"\\s*:\\s*\"([A-Za-z0-9_.-]+)\"").matcher(login.body());
        org.junit.jupiter.api.Assertions.assertTrue(token.find());
        assertEquals(403, postWithKey(client, url, token.group(1), "trader-issue", issue).statusCode());
        verifyCashApi(client, root, companyToken, token.group(1));

        assertEquals(400, postWithKey(client, url, companyToken, "fractional", issue.replace("1000", "1.5")).statusCode());

        var created = postWithKey(client, url, companyToken, "first", issue);
        assertEquals(201, created.statusCode(), created.body());
        var replay = postWithKey(client, url, companyToken, "first", issue);
        assertEquals(201, replay.statusCode(), replay.body());
        assertEquals(created.body(), replay.body());
        assertEquals(409, postWithKey(client, url, companyToken, "first", issue.replace("1000", "2000")).statusCode());
        assertEquals(409, postWithKey(client, url, companyToken, "second", issue).statusCode());
        var second = postWithKey(client, url, companyToken, "second", issue.replace("acme", "beta"));
        assertEquals(201, second.statusCode());
        var issuanceParser = new tools.jackson.databind.ObjectMapper();
        String firstId = issuanceParser.readTree(created.body()).get("id").stringValue();
        var initialBook = fetch(client, root.resolve("instruments/" + firstId + "/order-book"), companyToken);
        assertEquals("20", issuanceParser.readTree(initialBook.body()).get("asks").get(0).get("price").stringValue());
        assertEquals(1000, issuanceParser.readTree(initialBook.body()).get("asks").get(0).get("quantity").asLong());
        var searched = fetch(client, root.resolve("instruments?q=beTA"), companyToken);
        assertEquals(1, issuanceParser.readTree(searched.body()).get("items").size());
        assertEquals("BETA", issuanceParser.readTree(searched.body()).get("items").get(0).get("symbol").stringValue());
        var offers = issuanceParser.readTree(fetch(client, root.resolve("orders"), companyToken).body()).get("items");
        assertEquals(2, offers.size());
        for (var offer : offers) {
            assertEquals(204, cancelOrder(client, root, companyToken, offer.get("id").stringValue()));
        }

        var portfolioParser = new tools.jackson.databind.ObjectMapper();
        var portfolio = root.resolve("portfolio");
        var holdings = portfolioParser.readTree(fetch(client, portfolio, companyToken).body()).get("shares");
        assertEquals(2, holdings.size());
        assertEquals("ACME", holdings.get(0).get("symbol").stringValue());
        assertEquals(1000, holdings.get(0).get("available").asLong());
        assertEquals(0, holdings.get(0).get("reserved").asLong());
        assertEquals(portfolioParser.readTree(created.body()).get("id"), holdings.get(0).get("instrumentId"));
        assertEquals(0, portfolioParser.readTree(fetch(client, portfolio, token.group(1)).body()).get("shares").size());

        verifyOrderReservations(client, root, companyToken, token.group(1), holdings.get(1).get("instrumentId").stringValue());
        verifyMatching(client, root, companyToken, token.group(1), holdings.get(1).get("instrumentId").stringValue());
        verifyMarketOrders(client, root, companyToken, token.group(1), holdings.get(1).get("instrumentId").stringValue());
        verifyExpiry(client, root, companyToken, holdings.get(1).get("instrumentId").stringValue(), database);
        verifyTradeHistory(client, root, token.group(1), holdings.get(1).get("instrumentId").stringValue(), database);

        var page = fetch(client, root.resolve("instruments?limit=1"), token.group(1));
        assertEquals(200, page.statusCode(), page.body());
        var cursor = Pattern.compile("\"nextCursor\"\\s*:\\s*\"([a-f0-9-]+)\"").matcher(page.body());
        org.junit.jupiter.api.Assertions.assertTrue(cursor.find(), page.body());
        var next = fetch(client, root.resolve("instruments?limit=1&cursor=" + cursor.group(1)), token.group(1));
        assertEquals(200, next.statusCode(), next.body());
        org.junit.jupiter.api.Assertions.assertTrue(page.body().contains("ACME") && next.body().contains("BETA")
                || page.body().contains("BETA") && next.body().contains("ACME"), next.body());
        verifyLiveUpdates(client, root, companyToken, token.group(1), holdings.get(1).get("instrumentId").stringValue());
    }

    private static void verifyOrderReservations(HttpClient client, URI root, String company, String trader, String instrument)
            throws Exception {
        var orders = root.resolve("orders");
        var portfolio = root.resolve("portfolio");
        var book = root.resolve("instruments/" + instrument + "/order-book");
        var parser = new tools.jackson.databind.ObjectMapper();
        String buy = """
                {"instrumentId":"%s","side":"BUY","type":"LIMIT","quantity":2,"price":"5"}
                """.formatted(instrument);
        String sell = buy.replace("BUY", "SELL");

        assertEquals(403, postWithKey(client, orders, company, "company-buy", buy).statusCode());
        assertEquals(409, postWithKey(client, orders, trader, "trader-sell", sell).statusCode());

        var submitted = postWithKey(client, orders, trader, "buy", buy);
        assertEquals(201, submitted.statusCode(), submitted.body());
        assertEquals(submitted.body(), postWithKey(client, orders, trader, "buy", buy).body());
        assertEquals(409, postWithKey(client, orders, trader, "buy", buy.replace("\"5\"", "\"6\"")).statusCode());
        assertEquals(409, postWithKey(client, orders, trader, "over-buy", buy.replace("\"5\"", "\"6\"")).statusCode());

        var cash = parser.readTree(fetch(client, portfolio, trader).body()).get("cash").get(0);
        assertEquals("10.25", cash.get("available").stringValue());
        assertEquals("10", cash.get("reserved").stringValue());
        assertEquals(2, parser.readTree(fetch(client, book, trader).body()).get("bids").get(0).get("quantity").asLong());

        String buyId = parser.readTree(submitted.body()).get("id").stringValue();
        assertEquals(404, cancelOrder(client, root, company, buyId));
        assertEquals(204, cancelOrder(client, root, trader, buyId));
        assertEquals(204, cancelOrder(client, root, trader, buyId));
        cash = parser.readTree(fetch(client, portfolio, trader).body()).get("cash").get(0);
        assertEquals("20.25", cash.get("available").stringValue());
        assertEquals("0", cash.get("reserved").stringValue());

        var sale = postWithKey(client, orders, company, "sell", sell);
        assertEquals(201, sale.statusCode(), sale.body());
        var holding = parser.readTree(fetch(client, portfolio, company).body()).get("shares").get(1);
        assertEquals(998, holding.get("available").asLong());
        assertEquals(2, holding.get("reserved").asLong());
        assertEquals(409, postWithKey(client, orders, company, "oversell",
                sell.replace("\"quantity\":2", "\"quantity\":999")).statusCode());
        assertEquals(204, cancelOrder(client, root, company, parser.readTree(sale.body()).get("id").stringValue()));
        var mine = fetch(client, orders, trader);
        assertEquals(200, mine.statusCode(), mine.body());
        var mineItems = parser.readTree(mine.body()).get("items");
        assertEquals(1, mineItems.size());
        assertEquals(buyId, mineItems.get(0).get("id").stringValue());
        assertEquals("CANCELLED", mineItems.get(0).get("status").stringValue());
        var companyItems = parser.readTree(fetch(client, orders, company).body()).get("items");
        assertEquals(3, companyItems.size());
        assertEquals("SELL", companyItems.get(0).get("side").stringValue());
        holding = parser.readTree(fetch(client, portfolio, company).body()).get("shares").get(1);
        assertEquals(1000, holding.get("available").asLong());
        assertEquals(0, holding.get("reserved").asLong());
        assertEquals(0, parser.readTree(fetch(client, book, trader).body()).get("asks").size());
    }

    private static void verifyMatching(HttpClient client, URI root, String company, String trader, String instrument)
            throws Exception {
        var orders = root.resolve("orders");
        var book = root.resolve("instruments/" + instrument + "/order-book");
        var portfolio = root.resolve("portfolio");
        var parser = new tools.jackson.databind.ObjectMapper();
        String sell = """
                {"instrumentId":"%s","side":"SELL","type":"LIMIT","quantity":1,"price":"5"}
                """.formatted(instrument);
        var first = postWithKey(client, orders, company, "first-maker", sell);
        assertEquals(201, first.statusCode(), first.body());
        assertEquals(201, postWithKey(client, orders, company, "best-maker", sell.replace("\"5\"", "\"4\"")).statusCode());
        var last = postWithKey(client, orders, company, "last-maker", sell.replace("\"quantity\":1", "\"quantity\":2"));
        assertEquals(201, last.statusCode(), last.body());

        String buy = sell.replace("SELL", "BUY").replace("\"quantity\":1", "\"quantity\":3").replace("\"5\"", "\"6\"");
        var fill = postWithKey(client, orders, trader, "taker", buy);
        assertEquals(201, fill.statusCode(), fill.body());
        var filled = parser.readTree(fill.body());
        assertEquals(3, filled.get("filledQuantity").asLong());
        assertEquals("FILLED", filled.get("status").stringValue());
        var closedOrder = parser.readTree(fetch(client, orders, trader).body()).get("items").get(0);
        assertEquals("14", closedOrder.get("filledValue").stringValue());
        assertEquals(fill.body(), postWithKey(client, orders, trader, "taker", buy).body());

        var remaining = parser.readTree(fetch(client, book, trader).body()).get("asks");
        assertEquals(1, remaining.size());
        assertEquals("5", remaining.get(0).get("price").stringValue());
        assertEquals(1, remaining.get(0).get("quantity").asLong());
        assertEquals(409, cancelOrder(client, root, company, parser.readTree(first.body()).get("id").stringValue()));
        assertEquals(204, cancelOrder(client, root, company, parser.readTree(last.body()).get("id").stringValue()));

        var buyer = parser.readTree(fetch(client, portfolio, trader).body());
        assertEquals("6.25", buyer.get("cash").get(0).get("available").stringValue());
        assertEquals("0", buyer.get("cash").get(0).get("reserved").stringValue());
        assertEquals(3, buyer.get("shares").get(0).get("available").asLong());
        var seller = parser.readTree(fetch(client, portfolio, company).body());
        assertEquals("14", seller.get("cash").get(0).get("available").stringValue());
        assertEquals(997, seller.get("shares").get(1).get("available").asLong());
        assertEquals(0, seller.get("shares").get(1).get("reserved").asLong());

        String bid = buy.replace("\"quantity\":3", "\"quantity\":1");
        assertEquals(201, postWithKey(client, orders, trader, "resting-bid", bid).statusCode());
        var sellFill = postWithKey(client, orders, company, "sell-taker", sell);
        assertEquals(201, sellFill.statusCode(), sellFill.body());
        assertEquals("FILLED", parser.readTree(sellFill.body()).get("status").stringValue());
        buyer = parser.readTree(fetch(client, portfolio, trader).body());
        assertEquals("0.25", buyer.get("cash").get(0).get("available").stringValue());
        assertEquals(4, buyer.get("shares").get(0).get("available").asLong());
    }

    private static void verifyMarketOrders(HttpClient client, URI root, String company, String trader, String instrument)
            throws Exception {
        var orders = root.resolve("orders");
        var book = root.resolve("instruments/" + instrument + "/order-book");
        var portfolio = root.resolve("portfolio");
        var parser = new tools.jackson.databind.ObjectMapper();

        String marketBuy = """
                {"instrumentId":"%s","side":"BUY","type":"MARKET","quantity":4}
                """.formatted(instrument);
        var empty = postWithKey(client, orders, trader, "empty-market", marketBuy);
        assertEquals(201, empty.statusCode(), empty.body());
        assertEquals(0, parser.readTree(empty.body()).get("filledQuantity").asLong());
        assertEquals("CANCELLED", parser.readTree(empty.body()).get("status").stringValue());

        String deposit = """
                {"direction":"DEPOSIT","amount":"12.75","currency":"EUR"}
                """;
        assertEquals(201, postWithKey(client, root.resolve("cash-transfers"), trader, "market-deposit", deposit).statusCode());
        String ask = """
                {"instrumentId":"%s","side":"SELL","type":"LIMIT","quantity":2,"price":"5"}
                """.formatted(instrument);
        assertEquals(201, postWithKey(client, orders, company, "market-ask-one", ask).statusCode());
        var higher = postWithKey(client, orders, company, "market-ask-two", ask.replace("\"5\"", "\"6\""));
        assertEquals(201, higher.statusCode(), higher.body());

        assertEquals(409, postWithKey(client, orders, trader, "market-buy", marketBuy).statusCode());
        var quote = postWithKey(client, root.resolve("orders/preview"), trader, "quote", marketBuy);
        assertEquals(200, quote.statusCode(), quote.body());
        assertEquals("10", parser.readTree(quote.body()).get("total").stringValue());
        String confirmedBuy = marketBuy.replace("}", ",\"confirmedQuantity\":2,\"confirmedTotal\":\"10\"}");
        var fill = postWithKey(client, orders, trader, "market-buy", confirmedBuy);
        assertEquals(201, fill.statusCode(), fill.body());
        var result = parser.readTree(fill.body());
        assertEquals(2, result.get("filledQuantity").asLong());
        assertEquals("CANCELLED", result.get("status").stringValue());
        assertEquals(fill.body(), postWithKey(client, orders, trader, "market-buy", marketBuy).body());
        var buyer = parser.readTree(fetch(client, portfolio, trader).body());
        assertEquals("3", buyer.get("cash").get(0).get("available").stringValue());
        assertEquals("0", buyer.get("cash").get(0).get("reserved").stringValue());

        var levels = parser.readTree(fetch(client, book, trader).body());
        assertEquals(0, levels.get("bids").size());
        assertEquals(1, levels.get("asks").size());
        assertEquals("6", levels.get("asks").get(0).get("price").stringValue());

        String bid = ask.replace("SELL", "BUY").replace("\"quantity\":2", "\"quantity\":1").replace("\"5\"", "\"3\"");
        assertEquals(201, postWithKey(client, orders, trader, "market-resting-bid", bid).statusCode());
        var sale = postWithKey(client, orders, company, "market-sell",
                marketBuy.replace("BUY", "SELL").replace("}", ",\"confirmedQuantity\":1,\"confirmedTotal\":\"3\"}"));
        assertEquals(201, sale.statusCode(), sale.body());
        assertEquals(1, parser.readTree(sale.body()).get("filledQuantity").asLong());
        assertEquals("CANCELLED", parser.readTree(sale.body()).get("status").stringValue());
        var seller = parser.readTree(fetch(client, portfolio, company).body());
        assertEquals(2, seller.get("shares").get(1).get("reserved").asLong());
        assertEquals(204, cancelOrder(client, root, company, parser.readTree(higher.body()).get("id").stringValue()));
        seller = parser.readTree(fetch(client, portfolio, company).body());
        assertEquals(0, seller.get("shares").get(1).get("reserved").asLong());
    }

    private static void verifyTradeHistory(HttpClient client, URI root, String token, String instrument, DataSource database)
            throws Exception {
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE trades
                SET executed_at = CASE WHEN id = (SELECT min(id) FROM trades WHERE instrument_id = ?)
                                      THEN TIMESTAMPTZ '2026-01-01 10:00:10+00'
                                      ELSE TIMESTAMPTZ '2026-01-01 10:02:00+00' END
                WHERE instrument_id = ?
                """)) {
            var id = java.util.UUID.fromString(instrument);
            update.setObject(1, id);
            update.setObject(2, id);
            assertEquals(6, update.executeUpdate());
        }

        String path = "instruments/" + instrument + "/";
        var parser = new tools.jackson.databind.ObjectMapper();
        var page = fetch(client, root.resolve(path + "trades?limit=1"), token);
        assertEquals(200, page.statusCode(), page.body());
        var trades = parser.readTree(page.body());
        assertEquals("EUR", trades.get("currency").stringValue());
        assertEquals(1, trades.get("items").size());
        assertEquals("3", trades.get("items").get(0).get("price").stringValue());
        var next = fetch(client, root.resolve(path + "trades?limit=1&cursor=" + trades.get("nextCursor").stringValue()), token);
        assertEquals(200, next.statusCode(), next.body());
        assertEquals("5", parser.readTree(next.body()).get("items").get(0).get("price").stringValue());

        String query = "vwap?from=2026-01-01T10:00:00Z&to=2026-01-01T10:03:00Z&interval=1m";
        var response = fetch(client, root.resolve(path + query), token);
        assertEquals(200, response.statusCode(), response.body());
        var series = parser.readTree(response.body());
        assertEquals("EUR", series.get("currency").stringValue());
        var buckets = series.get("buckets");
        assertEquals(2, buckets.size());
        assertEquals("2026-01-01T10:00:00Z", buckets.get(0).get("start").stringValue());
        assertEquals("4", buckets.get(0).get("vwap").stringValue());
        assertEquals("2026-01-01T10:02:00Z", buckets.get(1).get("start").stringValue());
        assertEquals(6, buckets.get(1).get("volume").asLong());
        assertEquals("4.83333333", buckets.get(1).get("vwap").stringValue());

        var exclusiveEnd = fetch(client, root.resolve(path + query.replace("10:03:00", "10:02:00")), token);
        assertEquals(1, parser.readTree(exclusiveEnd.body()).get("buckets").size());
        assertEquals(400, fetch(client, root.resolve(path + query.replace("interval=1m", "interval=1s")), token).statusCode());
        assertEquals(404, fetch(client, root.resolve("instruments/" + java.util.UUID.randomUUID() + "/" + query), token).statusCode());
    }

    private static void verifyLiveUpdates(HttpClient client, URI root, String company, String trader, String instrument)
            throws Exception {
        var url = URI.create("ws://" + root.getAuthority() + "/api/v1/events");
        var denied = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> client.newWebSocketBuilder().buildAsync(url, new LiveMessages())
                        .get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(401, ((java.net.http.WebSocketHandshakeException) denied.getCause()).getResponse().statusCode());

        var listener = new LiveMessages();
        var socket = client.newWebSocketBuilder().header("Authorization", "Bearer " + trader)
                .buildAsync(url, listener).get(5, java.util.concurrent.TimeUnit.SECONDS);
        try {
            socket.sendText("""
                    {"action":"subscribe","topic":"portfolio"}
                    """, true).join();
            assertEquals("subscribed", listener.next().get("type").stringValue());
            var portfolio = listener.next();
            assertEquals("portfolio", portfolio.get("type").stringValue());
            assertEquals("0", portfolio.get("data").get("cash").get(0).get("available").stringValue());

            socket.sendText("""
                    {"action":"subscribe","topic":"order-book","instrumentId":"%s"}
                    """.formatted(instrument), true).join();
            assertEquals("subscribed", listener.next().get("type").stringValue());
            var book = listener.next();
            assertEquals("order-book", book.get("type").stringValue());
            long revision = book.get("revision").asLong();
            assertEquals(0, book.get("data").get("asks").size());

            String sell = """
                    {"instrumentId":"%s","side":"SELL","type":"LIMIT","quantity":1,"price":"9"}
                    """.formatted(instrument);
            assertEquals(201, postWithKey(client, root.resolve("orders"), company, "live-sell", sell).statusCode());
            var updatedBook = listener.next();
            assertEquals("order-book", updatedBook.get("type").stringValue());
            assertEquals(revision + 1, updatedBook.get("revision").asLong());
            assertEquals("9", updatedBook.get("data").get("asks").get(0).get("price").stringValue());

            assertEquals(201, postWithKey(client, root.resolve("cash-transfers"), trader, "live-deposit", """
                    {"direction":"DEPOSIT","amount":"2","currency":"EUR"}
                    """).statusCode());
            var updatedPortfolio = listener.next();
            assertEquals("portfolio", updatedPortfolio.get("type").stringValue());
            assertEquals("2", updatedPortfolio.get("data").get("cash").get(0).get("available").stringValue());

            var logout = HttpRequest.newBuilder(root.resolve("sessions/current"))
                    .header("Authorization", "Bearer " + trader).DELETE().build();
            assertEquals(204, client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(1008, listener.closed.get(5, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            socket.abort();
        }
    }

    private static class LiveMessages implements java.net.http.WebSocket.Listener {
        private final java.util.concurrent.BlockingQueue<String> messages = new java.util.concurrent.LinkedBlockingQueue<>();
        private final java.util.concurrent.CompletableFuture<Integer> closed = new java.util.concurrent.CompletableFuture<>();
        private final StringBuilder fragments = new StringBuilder();
        private final tools.jackson.databind.ObjectMapper parser = new tools.jackson.databind.ObjectMapper();

        @Override
        public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket socket, CharSequence text, boolean last) {
            fragments.append(text);
            if (last) {
                messages.add(fragments.toString());
                fragments.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket socket, int statusCode, String reason) {
            closed.complete(statusCode);
            return null;
        }

        tools.jackson.databind.JsonNode next() throws InterruptedException {
            String message = messages.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            if (message == null) {
                throw new AssertionError("WebSocket event timed out");
            }
            return parser.readTree(message);
        }
    }

    private static void verifyExpiry(HttpClient client, URI root, String company, String instrument, DataSource database)
            throws Exception {
        var orders = root.resolve("orders");
        String request = """
                {"instrumentId":"%s","side":"SELL","type":"LIMIT","quantity":1,"price":"11","expirationDays":1}
                """.formatted(instrument);
        assertEquals(400, postWithKey(client, orders, company, "invalid-expiry",
                request.replace("\"expirationDays\":1", "\"expirationDays\":91")).statusCode());
        var created = postWithKey(client, orders, company, "expires", request);
        assertEquals(201, created.statusCode(), created.body());
        var parser = new tools.jackson.databind.ObjectMapper();
        var id = java.util.UUID.fromString(parser.readTree(created.body()).get("id").stringValue());
        try (var connection = database.getConnection(); var update = connection.prepareStatement("""
                UPDATE exchange_orders SET expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second' WHERE id = ?
                """)) {
            update.setObject(1, id);
            assertEquals(1, update.executeUpdate());
        }
        String state = "";
        for (int attempt = 0; attempt < 30 && !"EXPIRED".equals(state); attempt++) {
            var response = fetch(client, orders, company);
            state = parser.readTree(response.body()).get("items").get(0).get("status").stringValue();
            if (!"EXPIRED".equals(state)) {
                Thread.sleep(100);
            }
        }
        assertEquals("EXPIRED", state);
        var holdings = parser.readTree(fetch(client, root.resolve("portfolio"), company).body()).get("shares");
        assertEquals(0, holdings.get(1).get("reserved").asLong());
        var book = parser.readTree(fetch(client, root.resolve("instruments/" + instrument + "/order-book"), company).body());
        assertEquals(0, book.get("asks").size());
        assertEquals("3", book.get("currentPrice").stringValue());
    }

    private static void verifyCurrency(HttpClient client, URI root, String company) throws Exception {
        String auth = """
                {"email":"fx@example.test","password":"testing-password-123"}
                """;
        assertEquals(201, post(client, root.resolve("accounts"),
                auth.replace("}", ",\"accountType\":\"TRADER\",\"displayName\":\"FX Trader\"}")).statusCode());
        var parser = new tools.jackson.databind.ObjectMapper();
        String trader = parser.readTree(post(client, root.resolve("sessions"), auth).body()).get("token").stringValue();
        var preference = root.resolve("portfolio/primary-currency");
        assertEquals(204, postWithKey(client, preference, trader, "usd-pref", "{\"currency\":\"USD\"}").statusCode());
        assertEquals(201, postWithKey(client, root.resolve("cash-transfers"), trader, "fx-deposit",
                "{\"direction\":\"DEPOSIT\",\"amount\":\"20\"}").statusCode());
        var offer = postWithKey(client, root.resolve("instruments"), company, "fx-offer",
                "{\"symbol\":\"FXTEST\",\"companyName\":\"FX Company\",\"currency\":\"EUR\","
                        + "\"initialShareQuantity\":10,\"initialPrice\":\"4\"}");
        assertEquals(400, offer.statusCode());
        offer = postWithKey(client, root.resolve("instruments"), company, "fx-offer",
                "{\"symbol\":\"FXCO\",\"companyName\":\"FX Company\",\"currency\":\"EUR\","
                        + "\"initialShareQuantity\":10,\"initialPrice\":\"4\"}");
        assertEquals(201, offer.statusCode(), offer.body());
        String id = parser.readTree(offer.body()).get("id").stringValue();
        var buy = postWithKey(client, root.resolve("orders"), trader, "fx-buy",
                "{\"instrumentId\":\"" + id + "\",\"side\":\"BUY\",\"type\":\"MARKET\",\"quantity\":2}");
        assertEquals(201, buy.statusCode(), buy.body());
        assertEquals("FILLED", parser.readTree(buy.body()).get("status").stringValue());
        assertEquals(204, postWithKey(client, preference, trader, "eur-pref", "{\"currency\":\"EUR\"}").statusCode());
        assertEquals(201, postWithKey(client, root.resolve("cash-transfers"), trader, "fx-withdraw",
                "{\"direction\":\"WITHDRAWAL\",\"amount\":\"4\"}").statusCode());
        var portfolio = parser.readTree(fetch(client, root.resolve("portfolio"), trader).body());
        assertEquals("5", portfolio.get("cash").get(1).get("available").stringValue());
        assertEquals("8", portfolio.get("shares").get(0).get("investedCost").stringValue());
        assertEquals("12", portfolio.get("valuation").get("total").stringValue());
        assertEquals("0", portfolio.get("valuation").get("profitLoss").stringValue());
        assertEquals(403, fetch(client, root.resolve("instruments/company"), trader).statusCode());
        var companyView = fetch(client, root.resolve("instruments/company"), company);
        assertEquals(200, companyView.statusCode(), companyView.body());
        assertEquals(2010, parser.readTree(companyView.body()).get("sharesOutstanding").asLong());
    }

    private static int cancelOrder(HttpClient client, URI root, String owner, String orderId) throws Exception {
        var request = HttpRequest.newBuilder(root.resolve("orders/" + orderId))
                .header("Authorization", "Bearer " + owner).DELETE().build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static void verifyCashApi(HttpClient client, URI root, String companyToken, String traderToken)
            throws Exception {
        var transfers = root.resolve("cash-transfers");
        String deposit = """
                {"direction":"DEPOSIT","amount":"25.50","currency":"eur"}
                """;
        String withdrawal = deposit.replace("DEPOSIT", "WITHDRAWAL").replace("25.50", "5.25");
        assertEquals(403, postWithKey(client, transfers, companyToken, "deposit", deposit).statusCode());
        assertEquals(409, postWithKey(client, transfers, traderToken, "withdraw", withdrawal).statusCode());
        var created = postWithKey(client, transfers, traderToken, "deposit", deposit);
        assertEquals(201, created.statusCode(), created.body());
        assertEquals(created.body(), postWithKey(client, transfers, traderToken, "deposit",
                deposit.replace("25.50", "25.5")).body());
        assertEquals(409, postWithKey(client, transfers, traderToken, "deposit",
                deposit.replace("25.50", "26")).statusCode());
        assertEquals(201, postWithKey(client, transfers, traderToken, "withdraw", withdrawal).statusCode());
        assertEquals(409, postWithKey(client, transfers, traderToken, "overdraw",
                withdrawal.replace("5.25", "25")).statusCode());

        var parser = new tools.jackson.databind.ObjectMapper();
        var portfolio = root.resolve("portfolio");
        var response = fetch(client, portfolio, traderToken);
        assertEquals(200, response.statusCode(), response.body());
        var cash = parser.readTree(response.body()).get("cash");
        assertEquals(1, cash.size());
        assertEquals("EUR", cash.get(0).get("currency").stringValue());
        assertEquals("20.25", cash.get(0).get("available").stringValue());
        assertEquals("0", cash.get(0).get("reserved").stringValue());
        assertEquals(0, parser.readTree(fetch(client, portfolio, companyToken).body()).get("cash").size());
    }

    private static void verifyOrderBook(HttpClient client, URI root, String token, DataSource database)
            throws Exception {
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            var ids = statement.executeQuery("SELECT id FROM instruments WHERE symbol = 'ACME'");
            org.junit.jupiter.api.Assertions.assertTrue(ids.next());
            var uri = root.resolve("instruments/" + ids.getString("id") + "/order-book");
            var empty = fetch(client, uri, token);
            assertEquals(200, empty.statusCode(), empty.body());
            var parser = new tools.jackson.databind.ObjectMapper();
            long initialRevision = parser.readTree(empty.body()).get("revision").asLong();
            assertEquals(0, parser.readTree(empty.body()).get("bids").size());
            assertEquals(404, fetch(client, root.resolve("instruments/" + java.util.UUID.randomUUID() + "/order-book"),
                    token).statusCode());

            assertEquals(5, statement.executeUpdate("""
                    INSERT INTO exchange_orders
                        (id, instrument_id, trader_id, side, order_type, quantity, filled_quantity, limit_price, status)
                    SELECT gen_random_uuid(), instruments.id, accounts.id, fixture.side, 'LIMIT',
                           fixture.quantity, fixture.filled, fixture.price, fixture.status
                    FROM instruments CROSS JOIN accounts CROSS JOIN (
                        VALUES ('BUY', 10, 4, 12.5, 'OPEN'),
                               ('BUY', 9, 0, 12.5, 'OPEN'),
                               ('BUY', 4, 0, 10.0, 'OPEN'),
                               ('SELL', 3, 0, 15.0, 'OPEN'),
                               ('SELL', 2, 0, 14.0, 'CANCELLED')
                    ) AS fixture(side, quantity, filled, price, status)
                    WHERE instruments.symbol = 'ACME' AND accounts.email = 'trader2@example.test'
                    """));

            var response = fetch(client, uri, token);
            assertEquals(200, response.statusCode(), response.body());
            var book = parser.readTree(response.body());
            assertEquals("EUR", book.get("currency").stringValue());
            assertEquals(initialRevision + 4, book.get("revision").asLong());
            assertEquals(2, book.get("bids").size());
            assertEquals("12.5", book.get("bids").get(0).get("price").stringValue());
            assertEquals(15, book.get("bids").get(0).get("quantity").asLong());
            assertEquals("10", book.get("bids").get(1).get("price").stringValue());
            assertEquals(1, book.get("asks").size());
            assertEquals("15", book.get("asks").get(0).get("price").stringValue());

            assertEquals(1, statement.executeUpdate("""
                    UPDATE exchange_orders SET status = 'CANCELLED' WHERE side = 'SELL' AND status = 'OPEN'
                      AND instrument_id = (SELECT id FROM instruments WHERE symbol = 'ACME')
                    """));
            var updated = parser.readTree(fetch(client, uri, token).body());
            assertEquals(initialRevision + 5, updated.get("revision").asLong());
            assertEquals(0, updated.get("asks").size());
        }
    }

    private static HttpResponse<String> postWithKey(HttpClient client, URI uri, String token, String key, String json)
            throws Exception {
        var request = HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> fetch(HttpClient client, URI uri, String token) throws Exception {
        var request = HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, URI uri, String json) throws Exception {
        var request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}

