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
                          "--GLAMM_DB_USER=postgres", "--GLAMM_DB_PASSWORD=", "--server.port=0")) {
            var database = context.getBean(DataSource.class);
            var flyway = context.getBean(Flyway.class);
            assertEquals("5", flyway.info().current().getVersion().getVersion());
            assertEquals(0, flyway.migrate().migrationsExecuted);

            try (var connection = database.getConnection();
                 var insert = connection.prepareStatement("""
                     INSERT INTO accounts (id, email, password_hash, account_type)
                     VALUES (gen_random_uuid(), ?, 'test-hash', ?)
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
            String registration = credentials.replace("}", ",\"accountType\":\"COMPANY\"}");
            assertEquals(201, post(client, accounts, registration).statusCode());
            assertEquals(409, post(client, accounts, registration.replace("new@", "NEW@")).statusCode());
            assertEquals(401, post(client, sessions, credentials.replace("123", "456")).statusCode());

            var login = post(client, sessions, credentials.replace("new@", "NEW@"));
            assertEquals(201, login.statusCode(), login.body());
            assertEquals("no-store", login.headers().firstValue("Cache-Control").orElseThrow());

            var token = Pattern.compile("\"token\"\\s*:\\s*\"([A-Za-z0-9_-]{43})\"").matcher(login.body());
            if (!token.find()) {
                throw new AssertionError("Login response did not contain a valid bearer token");
            }
            verifyInstrumentApi(client, root, token.group(1), credentials);
            verifyOrderBook(client, root, token.group(1), database);
            var logout = HttpRequest.newBuilder(root.resolve("sessions/current"))
                    .header("Authorization", "Bearer " + token.group(1)).DELETE().build();
            assertEquals(204, client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(401, client.send(logout, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static void verifyInstrumentApi(HttpClient client, URI root, String companyToken, String credentials)
            throws Exception {
        var url = root.resolve("instruments");
        String issue = """
                {"symbol":"acme","companyName":"Acme","currency":"EUR","initialShareQuantity":1000}
                """;
        var anonymous = HttpRequest.newBuilder(url).GET().build();
        assertEquals(401, client.send(anonymous, HttpResponse.BodyHandlers.discarding()).statusCode());

        String trader = credentials.replace("new@", "trader2@");
        assertEquals(201, post(client, root.resolve("accounts"),
                trader.replace("}", ",\"accountType\":\"TRADER\"}")).statusCode());
        var login = post(client, root.resolve("sessions"), trader);
        var token = Pattern.compile("\"token\"\\s*:\\s*\"([A-Za-z0-9_-]{43})\"").matcher(login.body());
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
        assertEquals(201, postWithKey(client, url, companyToken, "second", issue.replace("acme", "beta")).statusCode());

        var page = fetch(client, root.resolve("instruments?limit=1"), token.group(1));
        assertEquals(200, page.statusCode(), page.body());
        var cursor = Pattern.compile("\"nextCursor\"\\s*:\\s*\"([a-f0-9-]+)\"").matcher(page.body());
        org.junit.jupiter.api.Assertions.assertTrue(cursor.find(), page.body());
        var next = fetch(client, root.resolve("instruments?limit=1&cursor=" + cursor.group(1)), token.group(1));
        assertEquals(200, next.statusCode(), next.body());
        org.junit.jupiter.api.Assertions.assertTrue(page.body().contains("ACME") && next.body().contains("BETA")
                || page.body().contains("BETA") && next.body().contains("ACME"), next.body());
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
            assertEquals(0, parser.readTree(empty.body()).get("revision").asLong());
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
            assertEquals(4, book.get("revision").asLong());
            assertEquals(2, book.get("bids").size());
            assertEquals("12.5", book.get("bids").get(0).get("price").stringValue());
            assertEquals(15, book.get("bids").get(0).get("quantity").asLong());
            assertEquals("10", book.get("bids").get(1).get("price").stringValue());
            assertEquals(1, book.get("asks").size());
            assertEquals("15", book.get("asks").get(0).get("price").stringValue());

            assertEquals(1, statement.executeUpdate("""
                    UPDATE exchange_orders SET status = 'CANCELLED' WHERE side = 'SELL' AND status = 'OPEN'
                    """));
            var updated = parser.readTree(fetch(client, uri, token).body());
            assertEquals(5, updated.get("revision").asLong());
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

