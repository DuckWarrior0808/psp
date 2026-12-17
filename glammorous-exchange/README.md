# GLAMMorous Exchange

A simulated stock exchange with a JavaFX desktop client and a Spring Boot server backed by PostgreSQL. Companies issue and list shares. Traders deposit simulated cash and trade those shares through a price-time priority order book. All money, payments and trades are simulated.

## Features

- Trader and company accounts with registration, sign-in and sign-out. Sessions use signed bearer tokens that expire after eight hours.
- Share issuance: a company issues shares, and they are listed automatically with a sell order at the initial offering price.
- Instrument catalog with search by ticker or company name.
- Limit and market orders with price-time matching. Cash and shares are reserved when an order is placed and settled in the same transaction as the trade. Limit orders expire after 1–90 days. A market order asks for confirmation before a partial fill and cancels the rest.
- Simulated deposits and withdrawals in EUR or USD, with conversion at ECB reference rates.
- Portfolio with cash, holdings, cost, market value and unrealized return in the chosen primary currency, plus CSV export.
- Trade history and a VWAP chart with 1-minute, 5-minute, 1-hour and 1-day intervals.
- Live order book and portfolio updates over WebSocket.
- Company dashboard with listed shares, market value and 24-hour price change.
- Optional features: stop-limit orders, price alerts, listing approval by an administrator, Stripe sandbox deposits, fractional quantities and a market simulator that can follow a live Coinbase price. See [Optional features](#optional-features).

[API.md](API.md) describes the HTTP and WebSocket interface between the client and the server.

## Project structure

| Path | Contents |
| --- | --- |
| `server/` | Spring Boot REST and WebSocket server. SQL is written directly with `JdbcClient`, without an ORM. |
| `server/src/main/resources/db/migration/` | Flyway migrations that create and evolve the PostgreSQL schema. |
| `server/src/test/` | Integration test that starts an embedded PostgreSQL and exercises the HTTP and WebSocket API. |
| `client/` | JavaFX desktop client. |

## Requirements

- Windows with PowerShell 7 and a 64-bit JDK 21 (for example, Eclipse Temurin).
- Apache Maven 3.10 (verified with 3.10.2 and 3.10.3).
- VS Code with Extension Pack for Java, Maven for Java, and Spring Boot Extension Pack.
- Maven resolves Spring Boot 4.2.0 and JavaFX 21.0.5 from the POMs.

## Windows setup

1. Set the Windows user variable `JAVA_HOME` to the JDK 21 directory and add its `bin` directory to PATH.
2. Download the [Apache Maven binary ZIP](https://maven.apache.org/download.cgi), extract it, and add its `bin` directory to your user PATH.
3. Restart VS Code and open a fresh PowerShell 7 terminal. Verify the tools with:

```powershell
java -version
javac -version
mvn -version
```

All three commands should report Java 21. Open the folder containing the root `pom.xml` in VS Code and wait for `server` and `client` to appear in the Java Projects and Maven views.

## Build and test

Run this from the project root. It builds both modules and runs their tests.

```powershell
mvn clean install
```

To run only the server tests, use `mvn -pl server test`. The tests start an embedded PostgreSQL, so they do not need a local database.

## Start the server and client

In a PowerShell terminal at the project root, start the backend and wait for Tomcat to start on port 8080.

```powershell
mvn -pl server spring-boot:run
```

Open a second terminal at the project root and check the health endpoint.

```powershell
$health = Invoke-WebRequest -UseBasicParsing http://localhost:8080/api/health
$health.StatusCode
$health.Content
```

Expect HTTP 200 and JSON with `"status":"UP"` and `"service":"glamm-server"`.

In the second terminal, start the JavaFX client.

```powershell
mvn -pl client javafx:run
```

Click **Check server connection** in the JavaFX window and confirm it displays **Server status: UP**. With the postgres profile active, create a trader or company account, then sign in. Select an instrument to see its order book and VWAP chart. Open **Portfolio** to see cash and share balances. A trader uses **Simulated cash transfer** to deposit or withdraw funds. A company uses **Issue shares** to issue shares and automatically list them at the initial offering price. Search by ticker or company name and see the latest trade price in the instrument view. In **Orders**, submit a market or limit order for the selected instrument or cancel one of your open orders. The order book and portfolio update automatically over WebSocket. **Refresh data** reloads all views. The client defaults to http://localhost:8080; set the GLAMM_SERVER_URL environment variable before launching to point to a different server.

Close the client window to stop it. Press Ctrl+C in the backend terminal to stop the server.

## PostgreSQL and Flyway

The default launch serves the health endpoint without a database. To enable PostgreSQL, create a local login and database in a PostgreSQL administrator's `psql` session:

```sql
CREATE ROLE glamm LOGIN;
\password glamm
CREATE DATABASE glamm OWNER glamm;
```

Open PowerShell 7 at the project root and start Spring Boot with the `postgres` profile:

```powershell
$env:GLAMM_DB_PASSWORD = Read-Host 'PostgreSQL password' -MaskInput
mvn -pl server spring-boot:run '-Dspring-boot.run.profiles=postgres'
```

The default connection is `jdbc:postgresql://localhost:5432/glamm` as `glamm`. Set `GLAMM_DB_URL` and `GLAMM_DB_USER` to override those values. Flyway applies migrations in `server/src/main/resources/db/migration` at startup. The first migration creates the accounts table and enforces case-insensitive email uniqueness. If the connection fails, check that PostgreSQL is running and that the configured login owns the database.

## Troubleshooting

- If `git clone` on Windows reports `Filename too long`, run `git config --global core.longpaths true` and clone again, or clone into a short path such as `C:\src`.
- If PowerShell selects Java 8, run `Get-Command java -All` to find the Oracle Java shim. Put the JDK 21 `bin` directory first in that shell's PATH with `$env:Path = "$env:JAVA_HOME\bin;$env:Path"`. Save that line in your PowerShell profile if the system PATH lists Java 8 first.
- If `mvn` is missing, check that Maven's `bin` directory is in your user PATH and restart VS Code before opening a fresh terminal.
- If port 8080 is occupied, identify the process with `Get-NetTCPConnection -LocalPort 8080 -State Listen` and free the port before restarting this backend. The JavaFX client uses port 8080.
- If the client reports an unavailable server, run the health check above and inspect the server terminal for startup errors.
- If VS Code uses a different JDK, run **Java: Configure Java Runtime** and select JDK 21. Update any machine-specific paths in `.vscode/settings.json` if you move or reinstall the JDK or Maven.

## Design notes

- The source specification leaves the client-server message format unspecified. This implementation uses JSON over HTTP and WebSocket, as described in [API.md](API.md).
- Market orders execute immediately and cancel unfilled quantity. The server serializes order writes during settlement.
- Simulated EUR/USD conversion uses cached ECB reference rates from Frankfurter. Portfolio valuation is shown in the selected primary currency.
- Trades and cash transfers are simulated.

## Optional features

- In **Market tools**, place stop-limit orders and add private price alerts. Stops submit a limit order only after a new trade reaches the trigger.
- In **Portfolio**, use **Export portfolio CSV**. **Settings** includes theme and text size.
- To require administrator approval before listing, set GLAMM_LISTING_APPROVAL_REQUIRED=true and set GLAMM_ADMIN_EMAIL and a password of 12 to 128 characters in GLAMM_ADMIN_PASSWORD before starting the server. An administrator signs in normally and uses **Listing review**. Public registration has no administrator option. Keep the bootstrap password outside the repository.
- To route deposits through Stripe Sandbox, set GLAMM_PAYMENTS_STRIPE_TEST_KEY to a secret key beginning with sk_test_. No card details are entered in GLAMM. The default deposit flow stays local and simulated.
- Set GLAMM_SIMULATOR_ENABLED=true to generate demo orders for the dedicated SIMEX instrument. This is disabled by default.
- To make the simulator follow a real market, also set GLAMM_SIMULATOR_REFERENCE_PRODUCT to a Coinbase product ID such as BTC-EUR. The server reads that product's latest price from Coinbase's public WebSocket every 5 seconds; no API key or account is needed. SIMEX then follows the product's percentage price moves from the last SIMEX trade price, and the simulator places its orders within 0.25% of that price and reprices orders that drift more than 0.5% away. At the SIMEX price of about 10 EUR, a 0.1% move in the followed product is one cent. If no price arrives for a minute, the simulator falls back to random prices until the feed returns. Crypto markets trade around the clock, so the price moves during daytime demos too.
- With a reference product set, every share a company issues is linked to a random Coinbase product from GLAMM_SIMULATOR_REFERENCE_PRODUCTS (default `BTC-USD,ETH-USD,SOL-USD,XRP-USD,DOGE-USD,ADA-USD,LTC-USD,LINK-USD`). USD pairs are the default because they trade far more often on Coinbase than EUR pairs, and only the percentage change is used, so the currency does not matter. The instrument view shows the linked product. Two simulated traders trade the listing around a target price: the offering price multiplied by the product's price change since the listing, raised to the power GLAMM_SIMULATOR_REFERENCE_LEVERAGE (default 40). A 1% crypto rise therefore lifts the share by about 49%, and a 1% fall drops it by about 33%, and the target stays between 2% and 50 times the offering price. The simulated traders buy up offers below the target, including the company's original offering, and sell into bids above it. Their cash is refilled with 1,000,000 in the instrument's currency whenever it falls below 100,000.
- Set GLAMM_TRADING_FRACTIONAL_ENABLED=true to permit trade quantities of up to eight decimal places. Issuance continues to create whole shares.

## macOS and Linux launch

Install JDK 21, Maven and PostgreSQL. Create the glamm role and database using the PostgreSQL section above. Maven selects the JavaFX native artifacts for the operating system.

Start the backend from the project root using a shell such as Bash or Zsh:

```sh
read -s GLAMM_DB_PASSWORD
export GLAMM_DB_PASSWORD
mvn -pl server spring-boot:run -Dspring-boot.run.profiles=postgres
```

Open a second terminal at the same project root and run:

```sh
mvn -pl client javafx:run
```
