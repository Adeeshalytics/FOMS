# Financial Market Order Management System (FOMS)

[![CI](https://github.com/Adeeshalytics/FOMS/actions/workflows/ci.yml/badge.svg)](https://github.com/Adeeshalytics/FOMS/actions/workflows/ci.yml)

FOMS is a Java 21 / Spring Boot simulated exchange for portfolio and learning use. It never connects to a real venue, does not authenticate traders, and must not be used to trade real assets or money.

## Implemented scope

- PostgreSQL/Flyway persistence for instruments, orders, executions and audit events
- Limit and market order validation, lifecycle states, amendments and cancellation
- Deterministic, price-time matching with partial fills at the resting order's price
- Market orders are **IOC**: available liquidity is consumed and the remainder is cancelled
- Self-trade prevention stops matching at the first same-client order; it does not bypass that order to take later liquidity
- One order change at a time per instrument, using a PostgreSQL row lock; optimistic versions as a second line of defence
- Idempotent submission on `(clientId, clientOrderId)`: the same details replay the existing order (`200`); changed details return `409`
- Versioned REST API for instruments and orders, OpenAPI UI, health endpoint, validation/error DTOs, pagination

The API exposes instruments, order management, executions, audit history, order-book views, and basic statistics.

## Architecture

```mermaid
flowchart LR
  C[REST client] --> A[Spring MVC / DTO validation]
  A --> S[Order service]
  S --> L[Lock instrument row in PostgreSQL]
  L --> M[Price-time matcher]
  M --> P[(PostgreSQL: orders, executions, audit, outbox)]
  F[Flyway] --> P
  P --> O[Outbox publisher] --> K[[Kafka: executions]]
  K --> T[Settlement service]
  T --> D[(Settlement PostgreSQL: settlements, ledger)]
  T -->|messages it cannot process| X[[Kafka: executions.DLT]]
```

PostgreSQL is the only source of truth; the application keeps no order state in memory. Each submission reads only the resting orders it could match, best price first and then oldest, 100 at a time. One transaction saves the order changes, executions and audit events together. Order-book views are built from committed orders on every read.

## Concurrency

Submit, amend and cancel first lock the instrument's row (`SELECT ... FOR NO KEY UPDATE`). PostgreSQL holds that lock until the transaction commits or rolls back, so the next request for the instrument always sees the previous one's result. Because the lock is in the database, it also works across several application instances.

- Orders for the same instrument run one at a time; different instruments run in parallel.
- Amend and cancel load the order only after taking the lock, so they never act on a stale copy.
- Identical submissions name the same symbol, so the same lock makes the first one create the order and the rest replay it. Reusing a key on a different instrument is decided by the unique constraint.
- A request waits at most 3 seconds for a database lock. `FOMS_DB_LOCK_TIMEOUT` changes this. It applies to every connection, including Flyway migrations.

| Response | Meaning |
|---|---|
| `409 INVALID_STATE` | The request conflicts with current state, such as a reused client order ID or cancelling a filled order |
| `409 CONCURRENT_MODIFICATION` | Another request changed the same resource first; reload it before trying again |
| `503 BUSY` | The lock wait timed out and nothing was saved; send the same request again after `Retry-After` seconds |

## Events and settlement

Each execution is settled by a separate service in [settlement-service](settlement-service), which has its own database.

1. The transaction that saves an execution also saves an event in `outbox_events`. A rollback removes both.
2. A publisher reads unpublished events every 200 ms, sends them to Kafka, and marks them published only after Kafka has confirmed the whole batch. If anything fails, the batch is sent again. Trading continues while Kafka is down.
3. The settlement service saves one settlement and four ledger entries (shares and cash, for buyer and seller) in one transaction. The execution ID is the primary key, so a repeated event changes nothing.

Delivery is therefore at-least-once, and the settlement database records each execution once. The message format is fixed by [contracts/execution-event.json](contracts/execution-event.json), which both services test against.

| Problem in the settlement service | What happens |
|---|---|
| Message is unreadable or invalid | Goes to `executions.DLT` at once |
| Database is unreachable | Retried until it is back; nothing goes to `executions.DLT` |
| Any other error | Retried after 1, 2 and 4 seconds, then goes to `executions.DLT` |

After fixing the cause, send dead letters again with `scripts/replay-dead-letters.sh`. Compare every execution with every settlement and ledger entry with `scripts/reconcile.sh`.

[Failure tests](failure-tests/README.md) kill the settlement service, the publisher, Kafka and the whole FOMS app ten times each while orders arrive. In all four, every execution was settled exactly once.

## AWS

[infra](infra/README.md) contains Terraform for a short demo on ECS Fargate and RDS, with a budget alert. It costs about $3.50 a day until it is destroyed. It was deployed, tested and destroyed on 27 December 2026; the [result](infra/README.md#result) shows both databases matching.

## Matching and lifecycle

```mermaid
stateDiagram-v2
  [*] --> NEW
  NEW --> ACCEPTED
  ACCEPTED --> PARTIALLY_FILLED
  ACCEPTED --> FILLED
  PARTIALLY_FILLED --> PARTIALLY_FILLED
  PARTIALLY_FILLED --> FILLED
  ACCEPTED --> CANCELLED
  PARTIALLY_FILLED --> CANCELLED
```

For a buy, the lowest ask wins; for a sell, the highest bid wins. Equal prices use the earliest acceptance time, and equal times use the order ID so that results are repeatable. A crossing incoming order can execute against several resting orders. Example: a buy for 6 meets asks of 3 @ 99.00 then 5 @ 100.00, producing fills of 3 @ 99.00 and 3 @ 100.00. Quantity is integral and monetary values are `BigDecimal`; floating-point financial values are not used.

An amendment resets the accepted timestamp, deliberately losing queue priority. The amended order is matched immediately, so an amendment to a crossing price can execute at once.

## Run locally

The fastest route is Docker:

```bash
docker compose up --build
```

This starts both services, their databases and Kafka. Then use [Swagger UI](http://localhost:8080/swagger-ui.html), [OpenAPI JSON](http://localhost:8080/api-docs), or [health](http://localhost:8080/actuator/health).

To run the services outside Docker, start only what they depend on, then use JDK 21 and Maven. The defaults match these containers:

```bash
docker compose up -d --wait postgres settlement-postgres kafka
```

```bash
./mvnw spring-boot:run
```

```bash
./mvnw -f settlement-service spring-boot:run
```

Use `FOMS_DB_URL`, `FOMS_DB_USERNAME`, `FOMS_DB_PASSWORD` and `FOMS_KAFKA_BOOTSTRAP_SERVERS` for other servers, and `SETTLEMENT_DB_URL`, `SETTLEMENT_DB_USERNAME` and `SETTLEMENT_DB_PASSWORD` for the settlement database.

The Compose credentials are development-only defaults. Do not put production secrets in the repository or an `.env` file.

## Example

```bash
curl -X POST http://localhost:8080/api/v1/instruments \
  -H 'Content-Type: application/json' \
  -d '{"symbol":"ACME","name":"Acme Corp","assetType":"EQUITY","currency":"USD","tickSize":0.01}'

curl -X POST http://localhost:8080/api/v1/orders \
  -H 'Content-Type: application/json' \
  -d '{"clientId":"demo-a","clientOrderId":"ask-1","symbol":"ACME","side":"SELL","orderType":"LIMIT","quantity":10,"limitPrice":100.00}'
```

Additional read endpoints include `GET /api/v1/executions`, `GET /api/v1/orders/{orderId}/executions`, `GET /api/v1/orders/{orderId}/audit-events`, `GET /api/v1/order-books/{symbol}`, and `GET /api/v1/statistics/overview`.

## Tests

The tests need JDK 21 and a running Docker, because the integration tests start a real PostgreSQL and Kafka with Testcontainers. Without Docker the build fails; it does not skip them.

```bash
./mvnw clean verify
```

```bash
./mvnw -f settlement-service clean verify
```

Maven still succeeds if a test is disabled, so CI also runs this check, which fails if any test was skipped or an integration test class did not run:

```bash
scripts/check-tests-ran.py . && scripts/check-tests-ran.py settlement-service
```

This starts the whole system, trades over HTTP and reconciles both databases:

```bash
scripts/end-to-end.sh
```

| Tests | What they cover |
|---|---|
| Unit | Order lifecycle, price/time priority, self-trade prevention, order-book aggregation, API validation |
| `ConcurrencyIntegrationTest` | Crossing orders, competing takers, duplicate submissions, amend and cancel racing a fill, lock timeout, connection-pool bursts |
| `MultipleInstancesIntegrationTest` | Crossing orders sent to two application instances sharing one database |
| `MatchingBehaviourIntegrationTest` | Books larger than one fetch: agreement with matching in memory, self-trade stop, market orders, amendments |
| `OutboxIntegrationTest`, `OutboxPublisherIntegrationTest` | Event saved with its trade, rollback, existing executions, Kafka outage |
| `SettlementIntegrationTest` | Ledger entries, repeated messages, invalid messages, retries, database outage |
| `OrderMatchingIntegrationTest`, `ReadApiIntegrationTest` | Persisted partial fills, read endpoints, order-book views |

GitHub Actions runs all of them, and the end-to-end script, on every push.

## Performance

With 2 million orders, a submit that rests on the busiest instrument went from 28.0 ms to 3.7 ms (p50) when matching stopped loading the whole book. [benchmark/README.md](benchmark/README.md) has the method, full results, what did not improve, and the command to rerun it.

## Limitations and next work

- No user authentication or authorization; `clientId` is a simulation field, not a security identity.
- No real-market connectivity, high availability, risk controls, trading calendar, or regulatory controls.
- Order-book reads load every active order for the instrument, and `GET /api/v1/orders` sorts all orders by creation time without an index.
- Orders for one instrument are processed one at a time. Throughput and latency under contention have not been measured.
- Resubmitting an order after it was amended returns `409`, because the replay check compares against the amended quantity and price.
- "Settled" means recorded in the ledger. There is no T+1 date, netting or payment.
- Kafka runs as one broker with one copy of each message, kept for 7 days by default. Events lost that way can be sent again by clearing `published_at` in `outbox_events`.
- Published outbox rows are never deleted, so the table keeps growing.
