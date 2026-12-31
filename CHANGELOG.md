# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

---

## [Unreleased]

---

## [0.5.0] - 2026-12-30
### Added
- Module `api-gateway` (Spring Cloud Gateway on WebFlux, port 8080) with the route `/api/orders/**` to order-service: the prefix `/api` is removed, the method, the body and the headers pass, and the `Location` header of a `202` points to `/api/orders/{id}`. Any other path answers `404` and only `/actuator/health` is exposed
- `docs/adr/ADR-009-api-gateway.md`: the route, the correlation id, the internal secret, the rate limit and the errors of the gateway
- Correlation id in `api-gateway`: a valid `X-Correlation-Id` of the client is kept and a missing or invalid one is replaced by a UUID. The id goes to the downstream request and to every answer, also to `404` and error answers. The gateway writes one log line for each request with the id in the logging context
- Internal secret: `api-gateway` adds the header `X-Internal-Secret` to every request to order-service, replaces a value of the client and does not start with an empty setting. order-service has a filter that answers `401` in the error format of ADR-007 when the secret is missing or wrong, except on `/actuator/health`. An empty setting turns the check off
- Rate limit in `api-gateway`: the order route has the Redis rate limiter, 5 requests a second with a burst of 10 for each customer. The key is `X-Customer-Id`, and the address of the client when the header is missing, blank or longer than 64 characters. A request over the limit answers `429` in the error format with the headers of the limiter. When Redis is not available the requests pass and the gateway logs a warning
- Concurrency tests of the rate limit of `api-gateway`, 20 rounds each: 100 requests of one customer at the same moment, 5 customers at the same moment, and 100 requests without the header that share one address. The accepted requests stay between the burst capacity and the burst capacity plus the refill of the elapsed time, accepted and rejected requests add up to the sent ones, and the downstream server gets exactly the accepted ones
- Error answers and timeouts in `api-gateway`: a refused connection answers `503`, a connect or response timeout `504`, a closed connection or another network error `502`, a path without a route `404` and any other error `500`, all in the error format with the correlation id and without a host name, a port or a stack trace. The settings are `gateway.timeouts.connect` (2 s) and `gateway.timeouts.response` (10 s)
- Tests of the rate limit with a real Redis: the burst, the address key, the `429` answer, health, and Redis paused
- Dockerfile of `api-gateway` (build stage with the Maven cache, non-root user, port 8080, health check) and its `local` profile that reads `.env`
- `api-gateway` in the system test stack: its image is built from its Dockerfile, order-service and the gateway share the internal secret, and the system tests go through the gateway. `DirectAccessSystemTest` checks a direct call to order-service with and without the secret
- System tests of the gateway with the real services and Redis: the correlation id in the answer and in the messages of the three services, an invalid id replaced, no order without the secret and a forged secret replaced, the `Location` header that leads to the order, the rate limit (the burst, the `429` answer with its headers, no order for a rejected request, another customer, health not limited), and Redis paused (the requests pass and the limit works again after Redis runs)

### Changed
- The Maven version of all modules is `0.5.0-SNAPSHOT`
- ADR-005 records the Spring Cloud release train 2025.1.4, which includes the Gateway fixes of 2025.1.2 and 2025.1.3
- Engineering standards: the rules for `api-gateway` and for the settings of Spring Cloud Gateway
- Engineering standards: the rule for the logging context in reactive code
- ADR-007 records the `401` answer for a missing or wrong internal secret
- The test clients of the gateway wait 30 seconds, because the first request of a new context is slow on a CI machine
- The log of the built-in rate limiter is turned off, because it writes a stack trace for each request while Redis is down. The gateway logs one warning
- README: the gateway is in "Run the services" and "Try it" goes through the gateway, because order-service accepts only calls with the internal secret when `INTERNAL_SECRET` is set
- The placeholder of `INTERNAL_SECRET` in `.env.example` is one line
- README: the results of this milestone, the guarantees and the Known limitations of the gateway

---

## [0.4.0] - 2026-12-20
### Added
- Payment table `payment` in `payment-service` with a constraint for every payment state and a unique `payment_request_id`, and the `Payment` entity that allows only the legal state changes
- Outbox table, writer, poller and cleanup in `payment-service`, the same design as in the other services. The service sends to `payment.events`
- Inbox table `processed_message`, `InboxProcessor` and the Kafka consumer of `payment-service`: a command on `payment.commands` reaches a handler once per message id, a version conflict and a unique key conflict are retried up to 3 times, and a failing message goes to `payment.commands.dlt`.
- Idempotent payment in `payment-service`: `PaymentHandler` charges a new `payment_request_id` once and publishes the stored result again for a known one, in one transaction with the inbox row and the outbox row. The setting `payment.simulator.mode` (`SUCCESS`, `DECLINE`, `LOST_RESPONSE`, `NO_REPLY`) chooses the result of a new request
- `CancelPaymentCommand` in `payment-service`: a cancel refunds a charged payment, records `CANCELLED` when no payment exists and changes nothing otherwise. It answers `PaymentCancelled` with the outcome in every simulator mode, and a later charge with a cancelled key charges nothing
- Concurrency and repeat tests of the payment handlers in `payment-service`, 20 rounds each: two charges with one key, the same message twice, a charge and a cancel together, two cancels together, three commands with `LOST_RESPONSE`, and a failing command next to a good one. The tests check the payment, the inbox and the outbox rows in the database
- Payment result of an order in `order-service`: the column `payment_completed_at` records the first `PaymentCompleted`, a repeated result sends nothing, and a `PaymentCompleted` for a cancelled order sends `CancelPaymentCommand` so the customer is refunded. A confirmed order is left alone. `PaymentCancelled` is logged and no longer goes to the dead-letter topic
- Payment deadline job in `order-service`: every 5 seconds an order that awaits payment, is past its deadline, has no payment mark and fewer than 3 attempts gets one more attempt, a new deadline and the same `ProcessPaymentCommand`. Each order runs in its own transaction, two runs at the same moment retry an order once, and a paid order is left alone. The timeout is the setting `order.payment-retry.timeout`
- Unresolved payment path in `order-service`: an order that awaits payment, has no payment mark and 3 attempts is cancelled with `PAYMENT_UNRESOLVED` after its third deadline. In one transaction `ReleaseSeatCommand` and `CancelPaymentCommand` are written, so a charge that may exist is refunded. A `PaymentCompleted` at the same moment ends in one consistent path
- Steps 4a and 5 of the saga in `order-service`: `SeatConfirmFailed` sends `CancelPaymentCommand` and ends the order `CANCELLED(SEAT_LOST)`, and `SeatHoldExpired` does the same with `CANCELLED(HOLD_EXPIRED)` while the payment has not completed. After the payment completed, `SeatHoldExpired` is ignored and the confirm of the seat decides. The saga is complete and the two events no longer go to the dead-letter topic
- Module `system-tests`: it builds the three services from their Dockerfiles with `docker build` and runs them with PostgreSQL, Kafka and Redis in containers on one network. A helper changes a setting of one service without changing the others. The first test checks the happy path across the services: the order is `CONFIRMED`, the seat is `SOLD`, one payment is `CHARGED` and the correlation id is in every message
- System tests of the payment: with the three services in containers, `LOST_RESPONSE` ends `CONFIRMED` after one retry with one charge, `NO_REPLY` ends `CANCELLED(PAYMENT_UNRESOLVED)` after 3 attempts with no charge left, and `DECLINE` ends `CANCELLED(PAYMENT_DECLINED)` with the seat available again. A scenario takes seconds, because the system tests run with a payment timeout of 8 seconds
- System tests of the compensation paths: a seat that is lost (`CANCELLED(SEAT_LOST)`), a hold that expires (`CANCELLED(HOLD_EXPIRED)`) and a late payment, each with the payment `REFUNDED`. The final states of the three services for every path are in `docs/ARCHITECTURE.md`

### Changed
- ADR-004 records the column `version` and the amount rule of a cancelled payment
- The Maven version of all modules is `0.5.0-SNAPSHOT`
- ADR-004 records the mode `NO_REPLY`, the answer for each stored status and the two reason codes
- ADR-004 records the outcome of a cancel for every stored status
- ADR-002 records the rules for late and repeated messages: the late `PaymentCompleted` applies to cancelled orders, the payment mark, and step 5 only while the payment has not completed
- ADR-004 records the payment retry job, its interval, the deadline of each attempt and the rule that a paid order is skipped
- The payment timeout of 30 seconds is a setting and the saga uses it for the first deadline
- README: the saga limitation is removed and the guarantee of a clean state lists the compensation paths as built
- The Dockerfile of `payment-service` exposes the port `8083`
- Requirements of the README: the system tests need the `docker` command
- The system tests stop a restarted service with a signal, and the Kafka containers of the tests have a heap limit of 384 MB
- README: the payment service in "Try it" with the simulator modes, the results of this milestone, the guarantees and the Known limitations
- Engineering standards: the rules for unique key conflicts, jobs that work on many rows, concurrency and failure tests of handlers, and system tests

---

## [0.3.0] - 2026-12-07
### Added
- `docs/adr/ADR-007-order-api.md`: the order API with the `Idempotency-Key`, the answers and the errors
- `docs/adr/ADR-008-messaging-infrastructure.md`: the outbox, the inbox, the consumers, the topics and the correlation id
- Outbox table `outbox_event` and `OutboxWriter` in `inventory-service`. The expiry job writes a `SeatHoldExpired` event for each expired hold in the same transaction
- Outbox poller and cleanup in `inventory-service`: the poller sends the unpublished rows to Kafka in order, stops at the first failed send and keeps the rows that were sent. Both jobs can be turned off. The producer and the topic `inventory.events` are configured
- Inbox table `processed_message` and `SeatCommandHandler` in `inventory-service`: a command becomes a seat change and an event in one transaction with the inbox row, and a repeated message has no second effect
- Kafka consumer of `inventory-service`: it reads `inventory.commands`, calls the command handler and commits the offset after the database commit. A failing message is retried 3 times and goes to `inventory.commands.dlt`, bad messages go there at once. The correlation id is in every log line of a message
- Order table `orders` in `order-service` with a constraint for every order state and a unique idempotency key, and the `Order` entity that allows only the legal state changes
- Outbox table, writer, poller and cleanup in `order-service`, the same design as in `inventory-service`. The service sends to `inventory.commands` and `payment.commands`
- Inbox table `processed_message`, `InboxProcessor` and the Kafka consumers of `order-service`: two listeners read `inventory.events` and `payment.events`, a repeated message skips the handler, a version conflict is retried up to 3 times, and a failing message goes to its `.dlt` topic. Until the saga exists a handler only logs the messages
- Saga of `order-service`: `OrderSaga` turns `SeatHeld`, `SeatHoldRejected`, `PaymentCompleted`, `PaymentDeclined` and `SeatConfirmed` into order changes and commands in the outbox, in one transaction with the inbox row. A message that does not fit the state of the order is ignored with a warning
- `POST /orders` in `order-service`: it creates a `PENDING` order and writes `HoldSeatCommand` to the outbox in one transaction. The same `Idempotency-Key` with the same request returns the same order, another request answers `422`, and 20 requests at the same moment create one order. Every error is a `ProblemDetail`
- `GET /orders/{id}` in `order-service`: it returns the stored state of an order, `404` for an unknown order and `400` for an invalid id
- Correlation id filter in `order-service`: it takes a valid `X-Correlation-Id` or creates one, puts it in the logging context, sets it in the response header and removes it after the request. `POST /orders` uses it for `HoldSeatCommand`
- Sample seats for the `local` profile of `inventory-service`: the event `evt-demo` with the seats `A-1` to `A-20`, created once by a Liquibase changeset with the context `local`. The default profile and the `test` profile create none
- OpenAPI description of `order-service` at `/v3/api-docs` (springdoc 3.2.0, no Swagger UI): both endpoints with their headers, bodies and answers. The errors are described as `ProblemDetail` and every response has the `X-Correlation-Id` header
- Order flow test of `order-service` with PostgreSQL and a real Kafka broker. A test consumer plays `inventory-service` and `payment-service`: the orders end `CONFIRMED`, `CANCELLED(SEAT_UNAVAILABLE)` and `CANCELLED(PAYMENT_DECLINED)`, or stay `AWAITING_PAYMENT`. The same request twice and every event twice have one effect
- "Try it" part of the README: create an order, read it and see the held seat

### Changed
- ADR-005 and the engineering standards record the springdoc check: version 3.2.0 is built on Spring Boot 4.1. The project stays on Spring Boot 4.1.x
- Engineering standards: the package `messaging`, links to ADR-007 and ADR-008 and RFC 9457 for `ProblemDetail`
- The architecture document marks the saga steps by milestone
- Known limitations of the README: reading an order is not authorized, dead-letter topics have no reader and the inbox is not cleaned up
- Seat hold, confirm and release are split into steps that run inside the transaction of a caller and a helper for the attempts. The behavior does not change
- Known limitations of the README: seats come from the sample data of the `local` profile or from SQL
- README: the guarantees, the Measured results and the Known limitations show the state of `v0.3.0`
- Architecture document and engineering standards: the status line, the flow test and required test 10 in two parts

---

## [0.2.0] - 2026-11-22
### Added
- Seat table `seat_inventory` in `inventory-service` with a constraint for every seat state and the expiry index, and the `Seat` entity with a version for optimistic locking
- Seat hold in `inventory-service`: one conditional update decides the holder, the hold duration is configurable, and a repeated hold of the same order returns the existing hold
- Redis admission gate for seat holds in `inventory-service`: a second order is rejected without a database call, the gate can be turned off, and it is skipped when Redis fails or times out
- Seat confirm and release in `inventory-service`: both are safe to repeat, a late confirm succeeds when nobody else holds the seat, and a version conflict is retried up to 3 times before `SeatConflictException`
- Hold expiry job in `inventory-service`: one statement makes overdue holds available and returns them, two runs at the same time expire each hold once, and the job can be turned off
- Concurrency tests of the seat hold: 100 orders hold one seat at the same time, with the Redis gate on and off. Both give one holder. With the gate on one request reaches the database, with the gate off all 100 do
- Race test of seat confirm and the expiry job: 200 rounds with both started together, exactly one wins and no seat is sold with an expiry. A deterministic test makes the version conflict happen and checks the retry
- Repeated request tests: hold, confirm and release change the seat once, also when two requests arrive at the same moment
- Measured results of the concurrency tests in the README

### Changed
- ADR-001 amended: idempotent hold, version rule for raw updates, gate details, retry limit, late confirm and the corrected expiry SQL
- README and architecture document are easier to read on a phone: lists instead of wide tables, a Mermaid diagram and a heading for every part
- Engineering standards: rules for optional dependencies, scheduled jobs, optimistic lock retries, concurrency tests, retry tests, repeat tests and documents on a phone

---

## [0.1.0] - 2026-11-14
### Added
- `docs/adr/ADR-006-message-wire-format.md`: wire format and compatibility rules of messages
- `Topics` and `MessageTypes` in `common-events`: the four topic names of ADR-002 and the 13 message type names
- Inventory messages in `common-events`: three commands and five events as validated records, with the reason codes of `SeatHoldRejected` and `SeatConfirmFailed`
- Payment messages in `common-events`: two commands and three events as validated records, with the outcome codes of `PaymentCancelled`
- JSON codec in `common-events` (Jackson 3): `MessageCodec`, the registry of the 13 message types and the exceptions `UnknownMessageTypeException` and `InvalidMessageException`
- Serialization contract tests: a sample message and a stored JSON file for each of the 13 message types. The tests fail when the wire format changes

---

## [0.0.1] - 2026-11-08
### Added
- Monorepo root files: `.gitignore`, `.editorconfig`, `.gitattributes`, `.env.example`, `LICENSE`
- Root Maven parent POM on Spring Boot 4.1 and Spring Cloud 2025.1
- `docs/ARCHITECTURE.md`, `docs/ENGINEERING_STANDARDS.md` and decision records `ADR-001` to `ADR-005`
- CI workflow, Dependabot configuration, GitHub issue, pull request and milestone templates
- README with guarantees, Status table and Known limitations
- Local infrastructure with Docker Compose: PostgreSQL (three databases), Kafka (KRaft, single broker), Redis
- `common-events` module with the `MessageEnvelope` record
- `inventory-service` skeleton: Spring Boot application with PostgreSQL, Redis, a Liquibase baseline, a health endpoint, a Dockerfile and a Testcontainers smoke test
- `order-service` and `payment-service` skeletons: Spring Boot applications with PostgreSQL, Kafka producer and consumer settings, a Liquibase baseline, a health endpoint, Dockerfiles and Testcontainers smoke tests

[Unreleased]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.5.0...HEAD
[0.5.0]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.4.0...v0.5.0
[0.4.0]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.3.0...v0.4.0
[0.3.0]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.2.0...v0.3.0
[0.2.0]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/BatuhanBaysal/ticket-reservation-engine/compare/v0.0.1...v0.1.0
[0.0.1]: https://github.com/BatuhanBaysal/ticket-reservation-engine/releases/tag/v0.0.1
