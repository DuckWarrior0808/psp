# GLAMMorous Exchange API contract

This draft defines the interface for the JavaFX client and Spring Boot server. Registration, session, catalog, order book, simulated cash transfer and cash portfolio routes are implemented with the postgres profile. The remaining business routes are planned.

## Transport

Use JSON over HTTP for commands and queries. The local server defaults to `http://localhost:8080`. Use TLS for deployment. Business routes use `/api/v1`. The current health route remains `GET /api/health` and returns HTTP 200 with `{"service":"glamm-server","status":"UP"}`.

Use UUID strings for resource IDs, RFC 3339 UTC timestamps, integer share quantities, and decimal strings for prices and cash amounts. Include the ISO 4217 currency code in monetary responses. Page collection responses with `limit` and an opaque `cursor`. A null or absent next cursor indicates the last page.

Return validation and domain errors as `application/problem+json`, with `status`, `title`, `detail`, and a stable application `code`. Use 400 for malformed requests, 401 for missing or expired authentication, 403 for denied actions, 404 for absent resources, and 409 for conflicting state.

## HTTP routes

Paths below are relative to `/api/v1`. Registration accepts `email`, `password` (12 to 128 characters), and `accountType`. Login accepts `email` and `password` and returns `token` and `expiresAt`. Tokens expire after eight hours. Send `Authorization: Bearer <token>` to revoke the current session.

| Method and path | Request and successful response | Access |
| --- | --- | --- |
| `POST /accounts` | Email, password and account type (`TRADER` or `COMPANY`). Returns 201 with account ID and type. | Public |
| `POST /sessions` | Email and password. Returns 201 with an opaque bearer token and expiry. | Public |
| `DELETE /sessions/current` | Revokes the caller's token. Returns 204. | Signed in |
| `POST /instruments` | Accepts symbol, companyName, currency and initialShareQuantity. Symbols and currency codes are normalized to uppercase. Symbols are globally unique. Returns 201 with the instrument ID. | Company |
| `GET /instruments` | Returns items and nextCursor. Each item contains id, symbol, companyName and currency. The default limit is 20 and the maximum is 100. | Signed in |
| `GET /instruments/{id}/order-book` | Returns currency, revision, bids and asks. Each level contains price and the total remaining quantity. Bids are sorted highest first and asks lowest first. A new instrument has empty arrays and revision zero. | Signed in |
| `POST /orders` | Instrument ID, `BUY` or `SELL`, `MARKET` or `LIMIT`, and quantity. Limit orders require a price. Returns 201 with order ID, filled quantity and status. | Trader |
| `GET /orders` | Returns a page of the caller's orders. | Trader |
| `DELETE /orders/{id}` | Cancels the caller's remaining open quantity and releases its reservation. Returns 204. | Trader, own order |
| `GET /portfolio` | Returns the caller's available and reserved cash per currency in the cash array. Share holdings are planned. | Signed in |
| `POST /cash-transfers` | Direction (`DEPOSIT` or `WITHDRAWAL`), amount and currency. Returns 201 with id, direction, amount, currency and createdAt. Amount is a positive decimal string with at most 12 integer digits and 8 decimal places. A withdrawal above available cash returns 409. | Trader |
| `GET /instruments/{id}/vwap` | Takes `from`, `to` and `interval`. Returns ordered buckets with start time, volume and volume-weighted average price. Omit empty buckets. | Signed in |

Derive the account from the bearer token for private resources. Accept an `Idempotency-Key` on order creation, issuance and cash transfers. Return the original result for the same account, operation, key and payload. Return 409 if that key is reused with a different payload.

## Planned live updates

Use an authenticated WebSocket at `/api/v1/events`, with the bearer token in the upgrade request. The client sends JSON subscription messages such as `{"action":"subscribe","topic":"order-book","instrumentId":"<uuid>"}`. The server acknowledges the subscription and emits messages with `type`, `revision`, `occurredAt` and `data`. Support instrument book updates and private order and portfolio updates. Authorize private subscriptions against the session. On reconnect, subscribe again and reload affected HTTP snapshots. Use the book revision to discard updates older than the snapshot and reload if a revision is missed.

## Trading rules to confirm against the assignment

Price-time priority, positive whole shares and atomic reservation, matching and settlement are the baseline. A limit order may remain open after a partial fill. Confirm whether partial market execution requires explicit confirmation, whether an unfilled remainder is cancelled automatically, how issuance assigns initial holdings, and whether the MVP supports currency conversion. Cash transfers describe a simulated ledger, pending any explicit payment requirements.

