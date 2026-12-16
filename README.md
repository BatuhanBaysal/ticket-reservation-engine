# Ticket Reservation Engine

[![CI](https://github.com/BatuhanBaysal/ticket-reservation-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/BatuhanBaysal/ticket-reservation-engine/actions/workflows/ci.yml)

A backend for reserving event seats. The goal is that each seat is sold at most once, a repeated payment request charges once, and every order ends in a consistent state across services, including when messages repeat, payments time out, or holds expire.

Stack: Java 21, Spring Boot 4.1, Apache Kafka, PostgreSQL, Redis.

> **Status:** `v0.4.0` in progress, `v0.3.0` released. What exists is listed in the [changelog](CHANGELOG.md). Everything below labeled **Planned** is not built.

---

## What this project proves

- **One holder per seat under contention.** One conditional SQL UPDATE decides. Redis only rejects losers early ([ADR-001](docs/adr/ADR-001-seat-hold.md)). Test: 100 concurrent holds give 1 holder, with and without Redis. Numbers: [Measured results](#measured-results).
- **One order per `Idempotency-Key`.** A unique key on the order decides ([ADR-007](docs/adr/ADR-007-order-api.md)). Test: 20 concurrent requests with the same key give 1 order. Numbers: [Measured results](#measured-results).
- **One charge per payment request** (Planned). A unique `payment_request_id` and a stored result ([ADR-004](docs/adr/ADR-004-payment-timeout.md)). Test: a lost response gives 1 charge.
- **No lost or duplicate side effects** (`payment-service` is **Planned**). Transactional outbox and an inbox table in `inventory-service` and `order-service` ([ADR-003](docs/adr/ADR-003-outbox-and-inbox.md)). Test: the same message twice gives 1 effect.
- **Every failure ends in a clean state** (partly built). Orchestrated saga with compensation ([ADR-002](docs/adr/ADR-002-orchestrated-saga.md)). Built: the happy path and 2 cancellations. **Planned:** the 4 compensation paths.

Full test list: [ENGINEERING_STANDARDS.md](docs/ENGINEERING_STANDARDS.md).

---

## Architecture (Planned)

```mermaid
flowchart TD
    client([client])
    gateway["api-gateway :8080<br/>routing, rate limit,<br/>correlation id"]
    order["order-service :8081<br/>order API, saga orchestrator<br/>PostgreSQL order_db"]
    kafka[("Kafka<br/>single broker")]
    inventory["inventory-service :8082<br/>PostgreSQL, Redis"]
    payment["payment-service :8083<br/>PostgreSQL"]

    client --> gateway
    gateway --> order
    order <-->|commands and events| kafka
    kafka <--> inventory
    kafka <--> payment
```

Details, state machines and data model: [ARCHITECTURE.md](docs/ARCHITECTURE.md).

| Module              | Responsibility                                                    |
|:--------------------|:------------------------------------------------------------------|
| `common-events`     | Message envelope, commands and events as Java records, JSON codec |
| `inventory-service` | Seat state, holds, confirm, release, hold expiry                  |
| `order-service`     | Order API, saga state machine, retries                            |
| `payment-service`   | Simulated payments, idempotent by key                             |
| `api-gateway`       | Routing, rate limit, correlation id, internal secret              |

---

## Status

| Milestone | Scope                                                                                                      | Status |
|:----------|:-----------------------------------------------------------------------------------------------------------|:------:|
| `v0.0.1`  | Foundation: parent POM, docs, ADRs, CI, local infrastructure (Docker Compose), service skeletons           |   ✅    |
| `v0.1.0`  | Event and command contracts, serialization tests                                                           |   ✅    |
| `v0.2.0`  | Seat hold, confirm, release, expiry. Concurrency tests                                                     |   ✅    |
| `v0.3.0`  | Order API, idempotency key, saga (happy path and two cancellations), Kafka command handling, outbox, inbox |   ✅    |
| `v0.4.0`  | Idempotent payment, simulator modes, remaining saga steps, compensation tests                              |   🚧   |
| `v0.5.0`  | `api-gateway`: routing, rate limit, internal secret                                                        |   ⏳    |
| `v0.6.0`  | Micrometer metrics, load test, `docs/BENCHMARKS.md`                                                        |   ⏳    |
| `v1.0.0`  | ER diagram check, demo script, final Known limitations                                                     |   ⏳    |

✅ done  🚧 in progress  ⏳ planned

---

## Measured results

Measured by the tests with `mvn clean verify`. Each concurrency test runs 20 rounds on new data.

| Measurement                                      | Result                                       |
|:-------------------------------------------------|:---------------------------------------------|
| 100 concurrent holds, one seat, Redis gate on    | 1 holder, 99 rejected, 1 database update     |
| 100 concurrent holds, one seat, Redis gate off   | 1 holder, 99 rejected, 100 database updates  |
| Confirm and expiry at the same moment            | 1 winner in each of 200 rounds               |
| 20 requests, same `Idempotency-Key`, same moment | 1 order and 1 command in each of 20 rounds   |
| Same message twice, also at the same moment      | 1 effect, 1 event, 1 inbox row               |
| Order flow through a real broker                 | `CONFIRMED` and 2 cancellations, as expected |
| Broker paused, then running again                | Row stays unpublished, then it is published  |
| Tests passing                                    | 1169                                         |
| Hold latency p95, gate on vs off                 | Planned for `v0.6.0`                         |

---

## Tech stack

| Layer     | Tool                                       | Reason                                                  |
|:----------|:-------------------------------------------|:--------------------------------------------------------|
| Language  | Java 21                                    | Records for message types                               |
| Framework | Spring Boot 4.1                            | Boot 3.x has no OSS support after June 2026             |
| Messaging | Apache Kafka (KRaft)                       | Commands and events between services                    |
| Database  | PostgreSQL, Liquibase                      | One database per service, schema through migrations     |
| Cache     | Redis, Spring Data Redis                   | Seat hold gate, gateway rate limit                      |
| Gateway   | Spring Cloud Gateway (Spring Cloud 2025.1) | Routing and rate limit                                  |
| Testing   | JUnit, Testcontainers                      | Integration tests against real PostgreSQL, Redis, Kafka |
| Coverage  | JaCoCo                                     | Report only, no percentage gate                         |

---

## Known limitations

- No authentication. The customer id is a request header and anyone with an order id can read the order ([ADR-007](docs/adr/ADR-007-order-api.md)).
- The saga builds the happy path, two cancellations and step 3b with its end: an order whose payment has no reply after 3 attempts is cancelled. `SeatConfirmFailed` and `SeatHoldExpired` go to a dead-letter topic until `v0.4.0`. An order whose hold expires stays `AWAITING_PAYMENT`.
- Dead-letter topics have no reader and there is no replay. The inbox is not cleaned up ([ADR-008](docs/adr/ADR-008-messaging-infrastructure.md)).
- `payment-service` is a simulator. There is no real payment provider and no reconciliation job.
- One Kafka broker, one Redis, one PostgreSQL container with three databases. No failover.
- Each service runs as one instance. Two instances could send the rows of one order out of order ([ADR-008](docs/adr/ADR-008-messaging-infrastructure.md)).
- The hold time is one value for all seats (default 10 minutes).
- Redis is not needed for correctness. A stale Redis key can reject a valid hold until it expires, at most the hold duration ([ADR-001](docs/adr/ADR-001-seat-hold.md)).
- Seats come from the sample data of the `local` profile (the event `evt-demo`, seats `A-1` to `A-20`) or from SQL. There is no API to create seats.
- No frontend and no notification service in `v1.0.0` ([ADR-005](docs/adr/ADR-005-scope-and-platform.md)).
- Local only. No cloud deployment.

---

## Local setup

### Requirements

Java 21, Maven 3.9 and Docker. The tests start PostgreSQL, Redis and Kafka with Testcontainers, so Docker must be running when you run `mvn clean verify`.

### Build and start the infrastructure

```bash
git clone https://github.com/BatuhanBaysal/ticket-reservation-engine.git
cd ticket-reservation-engine
cp .env.example .env

mvn clean verify

docker compose --env-file .env \
  -f infra/docker-compose.yml up -d
docker compose --env-file .env \
  -f infra/docker-compose.yml ps
```

PostgreSQL listens on `POSTGRES_PORT`, Kafka on `9092`, Redis on `REDIS_PORT`. If a port is already in use, change it in `.env`.

### Run the services

Start each service in its own terminal with the `local` profile, which reads `.env`:

```bash
mvn -DskipTests install
mvn -pl order-service spring-boot:run \
  -Dspring-boot.run.profiles=local
mvn -pl inventory-service spring-boot:run \
  -Dspring-boot.run.profiles=local
mvn -pl payment-service spring-boot:run \
  -Dspring-boot.run.profiles=local
```

Health endpoints:

- order-service: `http://localhost:8081/actuator/health`
- inventory-service: `http://localhost:8082/actuator/health`
- payment-service: `http://localhost:8083/actuator/health`

The OpenAPI description of order-service is JSON: `http://localhost:8081/v3/api-docs`. There is no Swagger UI.

### Try it

Start the infrastructure, `inventory-service` and `order-service` as above. The `local` profile of `inventory-service` creates the event `evt-demo` with the seats `A-1` to `A-20`.

Create an order:

```bash
curl -i -X POST http://localhost:8081/orders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: demo-1" \
  -H "X-Customer-Id: customer-1" \
  -d '{"eventId":"evt-demo","seatId":"A-1"}'
```

The answer is `202` with the order id and a `Location` header. Read the order:

```bash
curl -i http://localhost:8081/orders/<orderId>
```

After a few seconds the status is `AWAITING_PAYMENT` with the amount `49.9000`. The seat is held:

```bash
docker compose --env-file .env \
  -f infra/docker-compose.yml exec postgres \
  psql -U ticket -d inventory_db \
  -c "SELECT seat_id, status FROM seat_inventory WHERE status <> 'AVAILABLE'"
```

The order stops here, because `payment-service` does not read `payment.commands` yet. Send the first request again with the same `Idempotency-Key`: the answer has the same order id and no second order exists.

To start again, stop the services and delete the data with `down -v` (see Stop).

### Stop

```bash
docker compose --env-file .env \
  -f infra/docker-compose.yml down
```

Add `-v` to delete the PostgreSQL data. The init script that creates the three databases runs only on the first start with an empty volume.

---

## License

MIT License. See [LICENSE](LICENSE).
