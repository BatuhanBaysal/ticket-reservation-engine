# Ticket Reservation Engine

[![CI](https://github.com/BatuhanBaysal/ticket-reservation-engine/actions/workflows/ci.yml/badge.svg)](https://github.com/BatuhanBaysal/ticket-reservation-engine/actions/workflows/ci.yml)

A backend for reserving event seats. The goal is that each seat is sold at most once, a repeated payment request charges once, and every order ends in a consistent state across services, including when messages repeat, payments time out, or holds expire.

Stack: Java 21, Spring Boot 4.1, Apache Kafka, PostgreSQL, Redis.

> **Status:** `v0.5.0` released. What exists is listed in the [changelog](CHANGELOG.md). Next: `v0.6.0`, metrics and the load test. Everything below labeled **Planned** is not built.

---

## What this project proves

- **One holder per seat under contention.** One conditional SQL UPDATE decides. Redis only rejects losers early ([ADR-001](docs/adr/ADR-001-seat-hold.md)). Test: 100 concurrent holds give 1 holder, with and without Redis. Numbers: [Measured results](#measured-results).
- **One order per `Idempotency-Key`.** A unique key on the order decides ([ADR-007](docs/adr/ADR-007-order-api.md)). Test: 20 concurrent requests with the same key give 1 order. Numbers: [Measured results](#measured-results).
- **One charge per payment request.** A unique `payment_request_id` and a stored result ([ADR-004](docs/adr/ADR-004-payment-timeout.md)). Test: the same request twice, also at the same moment, gives 1 charge, and a lost response gives 1 charge. Numbers: [Measured results](#measured-results).
- **No lost or duplicate side effects.** Transactional outbox and an inbox table in `inventory-service`, `order-service` and `payment-service` ([ADR-003](docs/adr/ADR-003-outbox-and-inbox.md)). Test: the same message twice gives 1 effect.
- **Every failure ends in a clean state.** Orchestrated saga with compensation ([ADR-002](docs/adr/ADR-002-orchestrated-saga.md)). Test: the happy path and the compensation paths end in the final states of the order, the seat and the payment, with the three services in containers. Numbers: [Measured results](#measured-results).
- **The entry point protects and traces every request.** The gateway keeps one correlation id through the three services, adds an internal secret that order-service requires, and limits the requests of each customer with Redis ([ADR-009](docs/adr/ADR-009-api-gateway.md)). Test: the same id in 6 messages, `401` without the secret, and a limit that counts right under 100 requests at the same moment. Numbers: [Measured results](#measured-results).

Full test list: [ENGINEERING_STANDARDS.md](docs/ENGINEERING_STANDARDS.md).

---

## Architecture (Planned)

```mermaid
flowchart TD
    client([client])
    gateway["api-gateway :8080<br/>routing, correlation id,<br/>secret, rate limit"]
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
| `system-tests`      | The three services in containers, tests across them               |
| `api-gateway`       | Routing, correlation id, internal secret, rate limit, errors      |

---

## Status

| Milestone | Scope                                                                                                      | Status |
|:----------|:-----------------------------------------------------------------------------------------------------------|:------:|
| `v0.0.1`  | Foundation: parent POM, docs, ADRs, CI, local infrastructure (Docker Compose), service skeletons           |   ✅    |
| `v0.1.0`  | Event and command contracts, serialization tests                                                           |   ✅    |
| `v0.2.0`  | Seat hold, confirm, release, expiry. Concurrency tests                                                     |   ✅    |
| `v0.3.0`  | Order API, idempotency key, saga (happy path and two cancellations), Kafka command handling, outbox, inbox |   ✅    |
| `v0.4.0`  | Idempotent payment, simulator modes, remaining saga steps, compensation tests                              |   ✅    |
| `v0.5.0`  | `api-gateway`: routing, rate limit, internal secret                                                        |   ✅    |
| `v0.6.0`  | Micrometer metrics, load test, `docs/BENCHMARKS.md`                                                        |   ⏳    |
| `v1.0.0`  | ER diagram check, demo script, final Known limitations                                                     |   ⏳    |

✅ done  🚧 in progress  ⏳ planned

---

## Measured results

Measured by the tests with `mvn clean verify`. Each concurrency test runs 20 rounds on new data. The system tests run the services in containers, through the gateway.

| Measurement                                      | Result                                                        |
|:-------------------------------------------------|:--------------------------------------------------------------|
| 100 concurrent holds, one seat, Redis gate on    | 1 holder, 99 rejected, 1 database update                      |
| 100 concurrent holds, one seat, Redis gate off   | 1 holder, 99 rejected, 100 database updates                   |
| Confirm and expiry at the same moment            | 1 winner in each of 200 rounds                                |
| 20 requests, same `Idempotency-Key`, same moment | 1 order and 1 command in each of 20 rounds                    |
| Same message twice, also at the same moment      | 1 effect, 1 event, 1 inbox row                                |
| Two payment commands, same key, same moment      | 1 payment and 1 charge in each of 20 rounds                   |
| Charge and cancel at the same moment             | `REFUNDED` or `CANCELLED`, never `CHARGED`, 20 rounds         |
| Two payment completions at the same moment       | 1 `ConfirmSeatCommand` in each of 20 rounds                   |
| Order flow through a real broker                 | `CONFIRMED` and 2 cancellations, as expected                  |
| Broker paused, then running again                | Row stays unpublished, then it is published                   |
| Lost payment reply, three services               | `CONFIRMED` after 1 retry, 1 charge                           |
| No payment reply, three services                 | `CANCELLED` after 3 attempts, seat free, payment `REFUNDED`   |
| Seat lost, hold expired, late payment            | `CANCELLED`, payment `REFUNDED`, no charge left               |
| 100 requests of one customer at once, gateway    | Burst of 10 plus 1 for each second, the rest `429`, 20 rounds |
| 5 customers at the same moment, gateway          | Each limited on its own, 20 rounds                            |
| Call to order-service without the secret         | `401`, no order created                                       |
| One request through the gateway                  | One correlation id in the answer and in 6 messages            |
| Redis paused, gateway                            | Requests pass, the limit works again after Redis runs         |
| Tests passing                                    | 2247                                                          |
| Hold latency p95, gate on vs off                 | Planned for `v0.6.0`                                          |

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
- The internal secret shows that a call came through the gateway, not who the customer is. The gateway and order-service share one secret ([ADR-009](docs/adr/ADR-009-api-gateway.md)).
- The key of the rate limit comes from a header of the client. A client can change `X-Customer-Id` and so avoid its limit. A request without the header is limited by its address ([ADR-009](docs/adr/ADR-009-api-gateway.md)).
- When Redis is not available the rate limit is not applied: the requests pass and the gateway logs a warning ([ADR-009](docs/adr/ADR-009-api-gateway.md)).
- The gateway runs as one instance and has no TLS ([ADR-009](docs/adr/ADR-009-api-gateway.md)).
- Dead-letter topics have no reader and there is no replay. The inbox is not cleaned up ([ADR-008](docs/adr/ADR-008-messaging-infrastructure.md)).
- `payment-service` is a simulator. There is no real payment provider and no reconciliation job. A charge with an unknown result is refunded after 3 attempts, about 90 seconds ([ADR-004](docs/adr/ADR-004-payment-timeout.md)).
- The payment timeout and the 3 attempts are the same for all orders. The timeout is a setting (default 30 seconds), the attempts are fixed.
- One Kafka broker, one Redis, one PostgreSQL container with three databases. No failover.
- Each service runs as one instance. Two instances could send the rows of one order out of order ([ADR-008](docs/adr/ADR-008-messaging-infrastructure.md)).
- The hold time is one value for all seats (default 10 minutes).
- Redis is not needed for correctness of a hold. A stale Redis key can reject a valid hold until it expires, at most the hold duration ([ADR-001](docs/adr/ADR-001-seat-hold.md)).
- Seats come from the sample data of the `local` profile (the event `evt-demo`, seats `A-1` to `A-20`) or from SQL. There is no API to create seats.
- No frontend and no notification service in `v1.0.0` ([ADR-005](docs/adr/ADR-005-scope-and-platform.md)).
- Local only. No cloud deployment.

---

## Local setup

### Requirements

Java 21, Maven 3.9 and Docker. The tests start PostgreSQL, Redis and Kafka with Testcontainers. The system tests also build the three services as images with `docker build`. So Docker must be running and the `docker` command must work when you run `mvn clean verify`. The first run builds the images and takes several minutes.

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
mvn -pl api-gateway spring-boot:run \
  -Dspring-boot.run.profiles=local
```

Health endpoints:

- order-service: `http://localhost:8081/actuator/health`
- inventory-service: `http://localhost:8082/actuator/health`
- payment-service: `http://localhost:8083/actuator/health`
- api-gateway: `http://localhost:8080/actuator/health`

order-service accepts a call only with the header `X-Internal-Secret`, with the value of `INTERNAL_SECRET` in `.env`. The gateway adds it, so use the gateway on port 8080. The health endpoint needs no secret. The OpenAPI description of order-service is JSON at `/v3/api-docs` on port 8081, and the call needs the header. There is no Swagger UI.

### Try it

Start the infrastructure, the three services and the gateway as above. The `local` profile of `inventory-service` creates the event `evt-demo` with the seats `A-1` to `A-20`.

Create an order:

```bash
curl -i -X POST http://localhost:8080/api/orders \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: demo-1" \
  -H "X-Customer-Id: customer-1" \
  -d '{"eventId":"evt-demo","seatId":"A-1"}'
```

The answer is `202` with the order id and a `Location` header, which points to `/api/orders/<orderId>`. Read the order:

```bash
curl -i http://localhost:8080/api/orders/<orderId>
```

After a few seconds the status is `CONFIRMED` with the amount `49.9000`. The seat is sold and one payment is charged:

```bash
docker compose --env-file .env \
  -f infra/docker-compose.yml exec postgres \
  psql -U ticket -d inventory_db \
  -c "SELECT seat_id, status FROM seat_inventory WHERE status <> 'AVAILABLE'"
docker compose --env-file .env \
  -f infra/docker-compose.yml exec postgres \
  psql -U ticket -d payment_db \
  -c "SELECT order_id, status FROM payment"
```

Send the first request again with the same `Idempotency-Key`: the answer has the same order id, and there is no second order and no second charge.

To see a compensation, stop `payment-service` and start it again with a simulator mode:

```bash
PAYMENT_SIMULATOR_MODE=NO_REPLY \
  mvn -pl payment-service spring-boot:run \
  -Dspring-boot.run.profiles=local
```

Create an order for the seat `A-2` with a new `Idempotency-Key`. The payment is charged and no reply is sent. About 90 seconds later the order is `CANCELLED` with the reason `PAYMENT_UNRESOLVED`, the seat is `AVAILABLE` again and the payment is `REFUNDED`.

The modes are `SUCCESS` (default), `DECLINE`, `LOST_RESPONSE` and `NO_REPLY`. With `LOST_RESPONSE` the first reply is lost and the retry gets the stored result: the order is `CONFIRMED` after about 30 seconds, with one charge.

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
