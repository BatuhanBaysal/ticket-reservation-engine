# Engineering Standards

Rules every module follows. A rule is **Planned** until the first module applies it.

## Backend

- Packages: `controller`, `service`, `repository`, `domain` and `messaging` (Kafka consumers, outbox, inbox and topic settings). No business logic in controllers.
- Input validation with Bean Validation. One global exception handler that returns `ProblemDetail` (RFC 9457).
- REST rules of order-service: [ADR-007](adr/ADR-007-order-api.md).
- A `500` response has no internal details. The exception goes to the log with its stack trace.
- Code that puts a value in the logging context removes it in a `finally` block.
- Every endpoint is described for OpenAPI: its headers, its body and every answer. The test of `/v3/api-docs` lists the paths, so a new endpoint fails it until it is described.
- Config profiles: `local`, `test`. Secrets come from environment variables.
- Actuator health endpoints. OpenAPI through springdoc 3.2.0, the version built on Boot 4.1 ([ADR-005](adr/ADR-005-scope-and-platform.md)). A newer springdoc line needs a newer Boot line.
- One multi-stage Dockerfile per service.
- `api-gateway` has no business logic and no database. It holds routes, filters and settings.
- The settings of Spring Cloud Gateway use the namespace of the server, `spring.cloud.gateway.server.webflux`. A route under the old namespace is not bound and does not exist.
- Reactive code does not rely on the logging context of a thread. The correlation id travels in the Reactor context, and a log line that must carry it sets the id in the logging context around the call and restores the old value.
- A secret never appears in a log line or in an answer. A comparison of secrets takes the same time for every value.
- The body of an error answer is made from the status only. The message of an exception, a host name and a stack trace go to the log, never to the client.
- A setting that turns a protection off is logged as a warning at the start.
- Correlation id in every log line (`correlationId` from the message envelope or request header).
- Money: `NUMERIC(19, 4)` in the database, `BigDecimal` in code.
- An optional dependency such as Redis never fails a request. The failure is logged as a warning and the request continues without it.
- The client of an optional dependency has a timeout of at most one second, so a stopped dependency does not hold a request.
- An entity changes its state only through methods that check the current state. It has no setters. A change that is not allowed throws `IllegalStateException` and leaves the entity unchanged.
- A scheduled job has an `enabled` setting and an `interval` setting. The `test` profile turns jobs off, so tests decide when a job runs.
- A job that works on many rows handles each row in a transaction of its own and checks the row again inside it. The failure of one row is logged and does not stop the others.
- A Kafka listener has an `enabled` setting. The `test` profile turns listeners off, and a test that needs one turns it on.

## Database

- All schema changes go through Liquibase. No manual tables.
- Constraints: unique, foreign key and check constraints where the rule is a data rule.
- Each index has a one-line reason next to its changeset (the `comment` of the changeset).
- Timestamps: `timestamptz` in the database, `Instant` in code.
- An operation that can lose an optimistic lock runs in a new transaction on each attempt, with at most 3 attempts.
- When two messages can create the same row, the attempts retry a unique key conflict like a version conflict. A violation of another constraint is not retried.
- A step that changes data requires an open transaction and does not retry. The caller opens the transaction and the attempts wrap all of it. A message handler runs the inbox insert, the change and the outbox write in one transaction.
- Sample data is a Liquibase changeset with a context. Liquibase runs a changeset with a context when the run has no context, so the default settings name a context that matches no sample data.
- ER diagram: [ARCHITECTURE.md](ARCHITECTURE.md).

## Messaging

- Envelope, outbox, inbox: [ADR-003](adr/ADR-003-outbox-and-inbox.md).
- Wire format and compatibility rules: [ADR-006](adr/ADR-006-message-wire-format.md).
- Code, poller, consumers, topics and correlation id: [ADR-008](adr/ADR-008-messaging-infrastructure.md).
- Services write and read messages with `MessageCodec` only. They do not configure their own JSON mapper for messages.
- Every message type has a sample message and a stored JSON file in the tests of `common-events`. A change of the wire format changes the file in the same pull request.
- Producer: `acks=all`, idempotence on. Consumer: manual commit after the database commit.
- Retry 3 times, then `<topic>.dlt`. Unknown and invalid messages go there without a retry.
- A handler ignores a message that does not fit the state and logs a warning. An unknown order and a payload the service does not handle are errors: they go to `<topic>.dlt` without a retry.

## Required tests

1. 100 concurrent holds on one seat, Redis gate on: 1 `SeatHeld`, 99 `SeatHoldRejected` (v0.2.0).
2. Same as 1, Redis gate off: 1 `SeatHeld`, 99 `SeatHoldRejected` (v0.2.0).
3. Confirm and expiry race on one seat: exactly one wins, no `SOLD` seat with an expiry (v0.2.0).
4. Same `Idempotency-Key` sent twice: 1 order, same response (v0.3.0).
5. Same message delivered twice: 1 business effect, for hold, charge and state change (v0.2.0 to v0.4.0).
6. Outbox, exception after the state change and before the commit: no message published (v0.3.0).
7. Outbox, broker down and then up: message published after recovery (v0.3.0).
8. `LOST_RESPONSE` payment: order `CONFIRMED`, 1 charge (v0.4.0).
9. No payment reply on 3 attempts: `CANCELLED(PAYMENT_UNRESOLVED)`, no charge remains (v0.4.0).
10. Saga, happy path and 4 compensation paths: final order and seat states match ARCHITECTURE.md (v0.3.0: the happy path and 2 cancellations, v0.4.0: the 4 compensation paths).
11. Serialization of each message type: round trip equals original (v0.1.0).
12. One API flow through the gateway: order `CONFIRMED` (v0.5.0).

- Unit tests follow Arrange-Act-Assert. Phases are separated by a blank line, without phase comments. One behavior per test.
- Integration tests use Testcontainers: real PostgreSQL, Redis and Kafka.
- A concurrency test starts all threads on a latch, so they begin together. It repeats for 20 rounds, each on a new seat, and checks the database state as well as the results.
- A retry path is not left to timing. A test runs the competing action between the load and the save, so the conflict always happens.
- A repeat test sends the same request twice, in sequence and at the same moment, and checks that the state and the version changed once.
- A handler test sends the same message twice, with the same message id, in sequence and at the same moment. It checks one effect, one event and one inbox row.
- A concurrency test of a handler checks the rows of the database and the rows of the outbox, not only what the threads return.
- A concurrency test of a rate limit allows the refill of the elapsed time: the accepted count may be the capacity plus the seconds that passed plus one, because the limiter counts whole seconds. The test measures the elapsed time itself, so it does not fail on a slow machine.
- A concurrency test is run once against the code without the protection it proves (the unique key, the version check or the transaction). It must fail there.
- A failure test throws after the state change, from a handler that wraps the real one, so the rollback of the state, the inbox row and the outbox row is checked in a real transaction.
- A test that proves a gate or a cache counts the calls that reach the database.
- A flow test through a real broker plays the services that do not exist yet with a test consumer. The test consumer reads and writes messages with `MessageCodec` only, so the test also proves the contract.
- A system test runs the real services in containers built from their Dockerfiles, and inserts its own data. It does not rely on sample data or on another test. A setting that it changes is a normal setting of the service, given as an environment variable.
- A system test calls the system through the gateway, like a client. A test of the access without the gateway calls a service directly.
- A system test waits for a state with a time limit and checks the state in the databases of the services. It never waits with a fixed sleep.
- A system test that restarts a service stops it with a signal, so its Kafka consumer leaves the group at once. A killed container keeps its partitions until the session timeout.
- A system test that lowers a setting of a service restores the shared value in `@AfterAll`, so the next test class finds the stack as its settings say.
- The client of a test waits at least 30 seconds for an answer. The first request of a new context is slow on a CI machine, and the default of 5 seconds fails there.
- A test of a broker outage pauses the Kafka container with Docker, so its port does not change. A test that needs Kafka has its own container and its own context.
- JaCoCo reports coverage. There is no percentage gate. The tests above are the quality bar.

## Documentation language

- English. Short, plain sentences.
- Present tense only for what exists. Everything else is labeled **Planned**.
- Say why and what resulted. Not "Redis gate added" but "Redis gate rejects losers without a database call; measured in v0.6.0".
- Numbers and evidence: latency, test count, coverage, load test result.
- No promotional adjectives.
- README keeps a Status table and a Known limitations section. Update the Status table at the end of each milestone.
- Keep documents readable on a phone: tables have at most three columns, diagrams are Mermaid and code lines are short.

## Git workflow

- Conventional Commits (`feat:`, `fix:`, `docs:`, `test:`, `build:`, `ci:`, `chore:`).
- Every change starts from an issue and ends in a PR that closes it (`Closes #n`).
- Branch names: `<type>/<short-description>`, for example `feat/inventory-service-skeleton`.
- Issue and PR titles use the same Conventional Commits prefix. The PR copies the issue's labels and milestone.
- PR description: what changed, why, how it was tested.
- `main` is protected by a ruleset: no direct pushes, no force pushes, no deletion. Changes go through pull requests.
- Merge method: rebase and merge by default. Squash and merge for Dependabot pull requests and for pull requests with fix-up commits.
- One tag and one release per milestone.
- The Maven version is the next release with the `-SNAPSHOT` suffix, for example `0.1.0-SNAPSHOT` during `v0.1.0`. The tag marks the release. The first pull request of the next milestone raises the version.
