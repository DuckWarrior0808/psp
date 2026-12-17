# GLAMMorous Exchange API contract

This document defines the interface between the JavaFX client and the Spring Boot server. Every route except the health check requires the server to run with the `postgres` profile.

## Transport

Use JSON over HTTP for commands and queries. The local server defaults to `http://localhost:8080`. Use TLS for deployment. Business routes use `/api/v1`. The current health route remains `GET /api/health` and returns HTTP 200 with `{"service":"glamm-server","status":"UP"}`.

Use UUID strings for resource IDs, RFC 3339 UTC timestamps, decimal share quantities (whole shares by default), and decimal strings for prices and cash amounts. Include the ISO 4217 currency code in monetary responses. Page collection responses with `limit` and an opaque `cursor`. A null or absent next cursor indicates the last page.

Return validation and domain errors as `application/problem+json`, with `status`, `title`, `detail`, and a stable application `code`. Use 400 for malformed requests, 401 for missing or expired authentication, 403 for denied actions, 404 for absent resources, and 409 for conflicting state.

## HTTP routes

Paths below are relative to `/api/v1`. Registration accepts `displayName` (up to 20 characters), `email`, `password` (6 to 128 characters), and `accountType`. Login accepts `email` and `password` and returns `token`, `expiresAt` and `accountType`. Tokens expire after eight hours. Send `Authorization: Bearer <token>` to revoke the current session.

| Method and path | Request and successful response | Access |
| --- | --- | --- |
| `POST /accounts` | Email, password and account type (`TRADER` or `COMPANY`). Returns 201 with account ID and type. | Public |
| `POST /sessions` | Email and password. Returns 201 with a signed JWT bearer token, expiry and account type. | Public |
| `DELETE /sessions/current` | Revokes the caller's token. Returns 204. | Signed in |
| `POST /instruments` | Accepts symbol (1 to 5 letters), companyName, currency, initialShareQuantity and initialPrice. The issuer receives the shares and automatically places a limit sell order for them. Returns 201 with the instrument ID. | Company |
| `GET /instruments` | Returns items and nextCursor. Each item contains id, symbol, companyName and currency. The default limit is 20 and the maximum is 100. Use q for a case-insensitive company name or ticker substring. | Signed in |
| `GET /instruments/company` | Returns the primary currency, total shares outstanding and market value, and the caller's listed shares. Each listed share includes its last price, market value and 24-hour price change when a reference trade is available. | Company |
| `GET /instruments/{id}/order-book` | Returns currency, revision, currentPrice, sharesOutstanding, bids and asks. Each level contains price and the total remaining quantity. Bids are sorted highest first and asks lowest first. A new instrument has empty arrays and revision zero. | Signed in |
| `POST /orders` | Accepts instrumentId, side (BUY or SELL), type (LIMIT or MARKET) and quantity. LIMIT requires price as a decimal string and accepts expirationDays (1–90, default 90); MARKET omits both. Returns 201 with id, filledQuantity and status. Reserves cash for buys and shares for sells. | Trader or issuer selling its own shares |
| `POST /orders/preview` | Accepts the fields of a MARKET order. Returns filledQuantity, total and currency for the current book without placing an order. | Signed in |
| `GET /orders` | Returns items and nextCursor for the caller's orders, newest first. Each item includes id, instrumentId, symbol, currency, side, type, quantity, filledQuantity, price, filledValue, expiresAt and status (including EXPIRED). | Signed in |
| `DELETE /orders/{id}` | Cancels the caller's remaining open quantity and releases its reservation. Returns 204, including for a repeat cancellation. | Own order |
| `GET /portfolio` | Returns the caller's available and reserved cash per currency in the cash array. Shares include quantity, cost, market value and unrealized return. Primary currency and portfolio valuation are also returned. | Signed in |
| `POST /portfolio/primary-currency` | Accepts currency (`EUR` or `USD`), for example `{"currency":"USD"}`. Returns 204. | Signed in |
| `POST /cash-transfers` | Direction (`DEPOSIT` or `WITHDRAWAL`) and amount. Currency defaults to the account primary currency. Returns 201 with id, direction, amount, currency and createdAt. Amount is a positive decimal string with at most 12 integer digits and 8 decimal places. Cross-currency withdrawals and purchases convert only the shortage from available EUR or USD at the cached reference rate. A request above the combined available cash returns 409. | Trader |
| `GET /instruments/{id}/trades` | Returns currency, items in descending trade ID order and nextCursor. Each item contains id, price, quantity and executedAt. Limits match the instrument catalog. | Signed in |
| `GET /instruments/{id}/vwap` | Takes RFC 3339 from and to timestamps and interval (1m, 5m, 1h or 1d). Returns currency and ordered buckets with start, volume and vwap. | Signed in |

Derive the account from the bearer token for private resources. Accept an `Idempotency-Key` on order creation, issuance and cash transfers. Return the original result for the same account, operation, key and payload. Return 409 if that key is reused with a different payload.

A limit order matches the best opposite price first and then the oldest order at that price. The resting order sets the execution price. A partial fill leaves the remainder OPEN; an exhausted order is FILLED. The exchange settles cash and shares in the same transaction, releases any price improvement to the buyer and excludes the caller's own orders. Replaying a submission returns the original immediate result. A MARKET order executes immediately at available book prices. A buy is limited by available cash; a sell requires the requested shares upfront. A partial fill requires explicit confirmation. POST the same MARKET order fields to /orders/preview for the current filledQuantity, total and currency, then submit that quote as confirmedQuantity and confirmedTotal. The server rejects stale or unconfirmed partial quotes. An unfilled remainder is cancelled. A partially executed MARKET order returns CANCELLED with a positive filledQuantity and never rests in the book.

VWAP buckets start at the requested from timestamp and cover an inclusive start and exclusive end. The requested range can span at most 1000 buckets. Empty buckets are omitted. Each price is total traded value divided by traded volume and rounded half-up to at most eight decimal places.

The simulated exchange uses Frankfurter ECB reference rates. If a valid rate or market price is unavailable, the corresponding valuation is null.

## Live updates

Connect to `/api/v1/events` with an `Authorization: Bearer <token>` upgrade header. Send a JSON message such as `{"action":"subscribe","topic":"order-book","instrumentId":"<uuid>"}` or `{"action":"subscribe","topic":"portfolio"}`. Use the same fields with `unsubscribe` to stop receiving updates. Each connection supports up to 16 instrument subscriptions and its own portfolio. A rejected or expired session cannot receive updates and an existing revoked connection closes with code 1008.

The server acknowledges each subscription and sends an initial snapshot. It checks committed data roughly once per second and sends an updated snapshot only when it changes. Events include type, revision, occurredAt and data. Order-book events also include instrumentId and use the persisted revision. Portfolio revisions are local to the connection. Each message contains a complete snapshot, so clients can replace their current view and subscribe again after reconnecting.

## Trading rules

Orders follow price-time priority. Reservation, matching and settlement happen atomically. Quantities are positive whole shares unless fractional mode is enabled. A limit order may remain open after a partial fill. A market order requires confirmation for a partial execution and cancels the rest. The primary currency is EUR or USD, and simulated conversion uses reference exchange rates. Cash transfers are simulated ledger entries unless Stripe sandbox deposits are enabled.

## Stop-limit orders and alerts

- POST /api/v1/stop-orders accepts instrumentId, side, quantity, triggerPrice, limitPrice and expirationDays (1–90). A BUY stop observes trades at or above the trigger; a SELL stop observes trades at or below it. On a new matching trade, it submits a limit order at the given limit and keeps the original expiry. Assets are reserved on trigger. If the limit order cannot be placed, the stop is recorded as rejected with the reason.
- GET /api/v1/stop-orders returns the current account's latest stop orders. DELETE /api/v1/stop-orders/{id} cancels a waiting stop. The response includes resultOrderId once the limit order is created.
- POST /api/v1/price-alerts accepts instrumentId, direction (ABOVE or BELOW) and targetPrice. Alerts are private and retained with the triggering trade price and time. GET /api/v1/price-alerts lists them; DELETE /api/v1/price-alerts/{id} cancels a waiting alert.

## Optional listing review

With approval enabled, POST /api/v1/instruments returns 202 and creates a pending listing request. Issuers can see their requests at GET /api/v1/listing-requests. Administrators can review requests and POST /api/v1/listing-requests/{id}/decision with approved and an optional reason (required on rejection). Approval creates the instrument and its initial sell order in one transaction.

## Sandbox deposits

When a Stripe test secret is configured, a deposit must include an idempotency key and use two decimal places. The exchange credits a successful sandbox PaymentIntent only. The test payment method is supplied by the server; the client provides no card details. Withdrawals remain simulated ledger entries.

Fractional mode accepts quantities up to eight decimal places for market, limit and stop-limit orders. In the default mode, new orders require whole shares.
