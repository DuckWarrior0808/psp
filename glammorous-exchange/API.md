# GLAMMorous Exchange API contract

This draft defines the interface for the JavaFX client and Spring Boot server. Registration, session, catalog, order book, simulated cash transfer, portfolio, order, trade history and VWAP routes are implemented with the postgres profile. The remaining business routes are planned.

## Transport

Use JSON over HTTP for commands and queries. The local server defaults to `http://localhost:8080`. Use TLS for deployment. Business routes use `/api/v1`. The current health route remains `GET /api/health` and returns HTTP 200 with `{"service":"glamm-server","status":"UP"}`.

Use UUID strings for resource IDs, RFC 3339 UTC timestamps, integer share quantities, and decimal strings for prices and cash amounts. Include the ISO 4217 currency code in monetary responses. Page collection responses with `limit` and an opaque `cursor`. A null or absent next cursor indicates the last page.

Return validation and domain errors as `application/problem+json`, with `status`, `title`, `detail`, and a stable application `code`. Use 400 for malformed requests, 401 for missing or expired authentication, 403 for denied actions, 404 for absent resources, and 409 for conflicting state.

## HTTP routes

Paths below are relative to `/api/v1`. Registration accepts `email`, `password` (12 to 128 characters), and `accountType`. Login accepts `email` and `password` and returns `token`, `expiresAt` and `accountType`. Tokens expire after eight hours. Send `Authorization: Bearer <token>` to revoke the current session.

| Method and path | Request and successful response | Access |
| --- | --- | --- |
| `POST /accounts` | Email, password and account type (`TRADER` or `COMPANY`). Returns 201 with account ID and type. | Public |
| `POST /sessions` | Email and password. Returns 201 with an opaque bearer token and expiry. | Public |
| `DELETE /sessions/current` | Revokes the caller's token. Returns 204. | Signed in |
| `POST /instruments` | Accepts symbol, companyName, currency and initialShareQuantity. Symbols and currency codes are normalized to uppercase. Symbols are globally unique. The issuer receives the initial shares. Returns 201 with the instrument ID. | Company |
| `GET /instruments` | Returns items and nextCursor. Each item contains id, symbol, companyName and currency. The default limit is 20 and the maximum is 100. | Signed in |
| `GET /instruments/{id}/order-book` | Returns currency, revision, bids and asks. Each level contains price and the total remaining quantity. Bids are sorted highest first and asks lowest first. A new instrument has empty arrays and revision zero. | Signed in |
| `POST /orders` | Accepts instrumentId, side (BUY or SELL), type (LIMIT or MARKET) and quantity. LIMIT requires price as a decimal string; MARKET omits price. Returns 201 with id, filledQuantity and status. Reserves cash for buys and shares for sells. | Trader or issuer selling its own shares |
| `GET /orders` | Returns items and nextCursor for the caller's orders, newest first. Each item includes id, instrumentId, symbol, currency, side, type, quantity, filledQuantity, price and status. | Signed in |
| `DELETE /orders/{id}` | Cancels the caller's remaining open quantity and releases its reservation. Returns 204, including for a repeat cancellation. | Own order |
| `GET /portfolio` | Returns the caller's available and reserved cash per currency in the cash array. The shares array returns instrumentId, symbol, available and reserved for each holding. | Signed in |
| `POST /cash-transfers` | Direction (`DEPOSIT` or `WITHDRAWAL`), amount and currency. Returns 201 with id, direction, amount, currency and createdAt. Amount is a positive decimal string with at most 12 integer digits and 8 decimal places. A withdrawal above available cash returns 409. | Trader |
| `GET /instruments/{id}/trades` | Returns currency, items in descending trade ID order and nextCursor. Each item contains id, price, quantity and executedAt. Limits match the instrument catalog. | Signed in |
| `GET /instruments/{id}/vwap` | Takes RFC 3339 from and to timestamps and interval (1m, 5m, 1h or 1d). Returns currency and ordered buckets with start, volume and vwap. | Signed in |

Derive the account from the bearer token for private resources. Accept an `Idempotency-Key` on order creation, issuance and cash transfers. Return the original result for the same account, operation, key and payload. Return 409 if that key is reused with a different payload.

A limit order matches the best opposite price first and then the oldest order at that price. The resting order sets the execution price. A partial fill leaves the remainder OPEN; an exhausted order is FILLED. The exchange settles cash and shares in the same transaction, releases any price improvement to the buyer and excludes the caller's own orders. Replaying a submission returns the original immediate result. A MARKET order executes immediately at available book prices. A buy is limited by available cash; a sell requires the requested shares upfront. Any unfilled quantity is cancelled, including when nothing can be filled. A partially executed MARKET order returns CANCELLED with a positive filledQuantity and never rests in the book.

VWAP buckets start at the requested from timestamp and cover an inclusive start and exclusive end. The requested range can span at most 1000 buckets. Empty buckets are omitted. Each price is total traded value divided by traded volume and rounded half-up to at most eight decimal places.

## Live updates

Connect to `/api/v1/events` with an `Authorization: Bearer <token>` upgrade header. Send a JSON message such as `{"action":"subscribe","topic":"order-book","instrumentId":"<uuid>"}` or `{"action":"subscribe","topic":"portfolio"}`. Use the same fields with `unsubscribe` to stop receiving updates. Each connection supports up to 16 instrument subscriptions and its own portfolio. A rejected or expired session cannot receive updates and an existing revoked connection closes with code 1008.

The server acknowledges each subscription and sends an initial snapshot. It checks committed data roughly once per second and sends an updated snapshot only when it changes. Events include type, revision, occurredAt and data. Order-book events also include instrumentId and use the persisted revision. Portfolio revisions are local to the connection. Each message contains a complete snapshot, so clients can replace their current view and subscribe again after reconnecting.

## Trading rules to confirm against the assignment

Price-time priority, positive whole shares and atomic reservation, matching and settlement are the baseline. A limit order may remain open after a partial fill. The current market order policy executes available quantities immediately and cancels the rest. Currency conversion is an open MVP question. Cash transfers describe a simulated ledger, pending any explicit payment requirements.

