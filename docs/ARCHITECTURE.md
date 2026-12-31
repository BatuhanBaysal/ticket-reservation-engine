# Architecture

Status: the message contracts, the seat table and rules, the order table, the payment table, the outbox, the inbox, the order API, the saga, the system test module and the route of the api-gateway describe code that exists. Everything else is **Planned**, except where a decision record is linked.

## Services

| Module              | Responsibility                                                                   | Data                             |
|:--------------------|:---------------------------------------------------------------------------------|:---------------------------------|
| `common-events`     | Message envelope, event and command records (Java `record`) and the JSON codec.  | none                             |
| `inventory-service` | Seat state, holds, confirm, release, expiry. [ADR-001](adr/ADR-001-seat-hold.md) | PostgreSQL `inventory_db`, Redis |
| `order-service`     | Order API, saga orchestration. [ADR-002](adr/ADR-002-orchestrated-saga.md)       | PostgreSQL `order_db`            |
| `payment-service`   | Simulated payments, idempotent by key. [ADR-004](adr/ADR-004-payment-timeout.md) | PostgreSQL `payment_db`          |
| `api-gateway`       | Entry point: route, secret, rate limit. [ADR-009](adr/ADR-009-api-gateway.md)    | Redis                            |

Every service that publishes messages has an outbox and an inbox ([ADR-003](adr/ADR-003-outbox-and-inbox.md)).

## Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant O as order-service
    participant I as inventory-service
    participant P as payment-service
    C->>O: POST /orders (Idempotency-Key)
    O->>I: HoldSeatCommand
    I-->>O: SeatHeld
    O->>P: ProcessPaymentCommand
    P-->>O: PaymentCompleted
    O->>I: ConfirmSeatCommand
    I-->>O: SeatConfirmed
    Note over O: order CONFIRMED
```

Compensation paths (details in ADR-002 and ADR-004):

| Trigger                                  | Result                                                        |
|:-----------------------------------------|:--------------------------------------------------------------|
| `SeatHoldRejected`                       | `CANCELLED(SEAT_UNAVAILABLE)`                                 |
| `PaymentDeclined`                        | release seat, `CANCELLED(PAYMENT_DECLINED)`                   |
| `SeatHoldExpired`, payment not completed | cancel payment, `CANCELLED(HOLD_EXPIRED)`                     |
| `SeatConfirmFailed`                      | refund, `CANCELLED(SEAT_LOST)`                                |
| No payment reply after 3 attempts        | release seat, cancel payment, `CANCELLED(PAYMENT_UNRESOLVED)` |
| Late `PaymentCompleted`, order cancelled | cancel payment, the customer is refunded                      |

Saga steps by milestone ([ADR-002](adr/ADR-002-orchestrated-saga.md)):

- `v0.3.0`: steps 1, 2, 2a, 3, 3a and 4 are built (see Order API and Saga).
- `v0.4.0` builds the late `PaymentCompleted` rule, step 3b with its end after the third attempt, and the steps 4a and 5 (see Saga). The saga is complete.

## State machines

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> AWAITING_PAYMENT: SeatHeld
    PENDING --> CANCELLED: SeatHoldRejected
    AWAITING_PAYMENT --> CONFIRMED: SeatConfirmed
    AWAITING_PAYMENT --> CANCELLED: declined / expired / lost / unresolved
    CONFIRMED --> [*]
    CANCELLED --> [*]
```

```mermaid
stateDiagram-v2
    [*] --> AVAILABLE
    AVAILABLE --> HELD: hold
    HELD --> AVAILABLE: release / expiry
    HELD --> SOLD: confirm
```

## Message contracts

Every message is the payload of the envelope (ADR-003) and is written as JSON ([ADR-006](adr/ADR-006-message-wire-format.md)). The records live in `common-events`, the topic names in `Topics` and the type names in `MessageTypes`.

### Inventory messages

Topic `inventory.commands`, sent by order-service, read by inventory-service:

| Message              | Fields                         |
|:---------------------|:-------------------------------|
| `HoldSeatCommand`    | `orderId`, `eventId`, `seatId` |
| `ConfirmSeatCommand` | `orderId`, `eventId`, `seatId` |
| `ReleaseSeatCommand` | `orderId`, `eventId`, `seatId` |

Topic `inventory.events`, sent by inventory-service, read by order-service:

| Message             | Fields                                                   |
|:--------------------|:---------------------------------------------------------|
| `SeatHeld`          | `orderId`, `eventId`, `seatId`, `price`, `holdExpiresAt` |
| `SeatHoldRejected`  | `orderId`, `eventId`, `seatId`, `reason`                 |
| `SeatConfirmed`     | `orderId`, `eventId`, `seatId`                           |
| `SeatConfirmFailed` | `orderId`, `eventId`, `seatId`, `reason`                 |
| `SeatHoldExpired`   | `orderId`, `eventId`, `seatId`                           |

Field types: `orderId` is a UUID. `eventId`, `seatId` and `reason` are text. `price` is a decimal amount greater than zero. `holdExpiresAt` is a UTC timestamp. No field may be null and text fields must not be blank.

`SeatHeld` carries the price because order-service needs the amount for `ProcessPaymentCommand` (ADR-002, step 2).

Reason codes are text, not enums, so a new code does not break an old consumer:

| Message             | Codes                                |
|:--------------------|:-------------------------------------|
| `SeatHoldRejected`  | `SEAT_UNAVAILABLE`, `SEAT_NOT_FOUND` |
| `SeatConfirmFailed` | `HOLD_NOT_FOUND`, `SEAT_TAKEN`       |

### Payment messages

Topic `payment.commands`, sent by order-service, read by payment-service:

| Message                 | Fields                                  |
|:------------------------|:----------------------------------------|
| `ProcessPaymentCommand` | `paymentRequestId`, `orderId`, `amount` |
| `CancelPaymentCommand`  | `paymentRequestId`, `orderId`           |

Topic `payment.events`, sent by payment-service, read by order-service:

| Message            | Fields                                   |
|:-------------------|:-----------------------------------------|
| `PaymentCompleted` | `paymentRequestId`, `orderId`, `amount`  |
| `PaymentDeclined`  | `paymentRequestId`, `orderId`, `reason`  |
| `PaymentCancelled` | `paymentRequestId`, `orderId`, `outcome` |

Field types: `paymentRequestId` and `orderId` are UUIDs. `amount` is a decimal amount greater than zero. `reason` and `outcome` are text. No field may be null and text fields must not be blank.

In the saga, `paymentRequestId` equals the order id (ADR-002, step 2). payment-service stores and looks up requests by `paymentRequestId` only (ADR-004).

`outcome` of `PaymentCancelled` is a text code, not an enum:

| Code        | Meaning                                                     |
|:------------|:------------------------------------------------------------|
| `REFUNDED`  | The payment had been charged and was refunded               |
| `CANCELLED` | No charge existed. A later charge with this key is rejected |

### Codec

`MessageCodec` in `common-events` writes an envelope as JSON and reads it back. On reading it takes the payload class from `type`. Instants are ISO-8601 text and amounts are decimal strings. Fields the record does not have are ignored.

| Case                                                                                                | Result                        |
|:----------------------------------------------------------------------------------------------------|:------------------------------|
| `type` is not registered                                                                            | `UnknownMessageTypeException` |
| Malformed JSON, a missing envelope or payload field, or a value that breaks the rules of its record | `InvalidMessageException`     |
| On writing, the payload class does not match `type`                                                 | `InvalidMessageException`     |

### Contract tests

Every message type has a sample message in the tests of `common-events` and a stored JSON file in `src/test/resources/contracts/<Type>.json`. The tests check three things: the codec writes the stored JSON, it reads the stored JSON back into the sample, and a round trip returns the same message. A change of a field name or format fails these tests, and the stored file changes in the same pull request ([ADR-006](adr/ADR-006-message-wire-format.md)).

## Data model

Money columns use `NUMERIC(19, 4)` and `BigDecimal` in code. Timestamps are `timestamptz`.

### Overview

`SEAT_INVENTORY`, `OUTBOX_EVENT` and `PROCESSED_MESSAGE` exist in `inventory_db`. `ORDERS`, `OUTBOX_EVENT` and `PROCESSED_MESSAGE` exist in `order_db`. `PAYMENT`, `OUTBOX_EVENT` and `PROCESSED_MESSAGE` exist in `payment_db`.

```mermaid
erDiagram
    ORDERS {
        uuid id PK
        text idempotency_key UK
        text customer_id
        text event_id
        text seat_id
        numeric amount
        text status
        text cancel_reason
        timestamptz payment_deadline
        int payment_attempts
        timestamptz payment_completed_at
        bigint version
    }
    SEAT_INVENTORY {
        uuid id PK
        text event_id
        text seat_id
        text status
        uuid held_by_order_id
        timestamptz hold_expires_at
        numeric price
        bigint version
    }
    PAYMENT {
        uuid id PK
        uuid payment_request_id UK
        uuid order_id
        numeric amount
        text status
        timestamptz created_at
        timestamptz updated_at
        bigint version
    }
    OUTBOX_EVENT {
        uuid id PK
        text topic
        text message_key
        jsonb payload
        timestamptz created_at
        timestamptz published_at
    }
    PROCESSED_MESSAGE {
        uuid message_id PK
        text consumer
        timestamptz processed_at
    }
```

`OUTBOX_EVENT` and `PROCESSED_MESSAGE` exist in all three databases. The three databases are separate. The diagram shows them together for reading only.

### Indexes

The reason for each index is recorded next to its Liquibase changeset.

- `seat_inventory (hold_expires_at) WHERE status = 'HELD'`: the expiry job reads only held rows.
- `orders (payment_deadline) WHERE status = 'AWAITING_PAYMENT'`: the retry job reads only these rows.
- `outbox_event (created_at) WHERE published_at IS NULL`: the poller reads only unpublished rows.

### Seat table

`seat_inventory` in `inventory_db` ([ADR-001](adr/ADR-001-seat-hold.md)), created by the Liquibase changeset `001-seat-inventory`.

| Column             | Type            | Rule                                   |
|:-------------------|:----------------|:---------------------------------------|
| `id`               | `uuid`          | primary key                            |
| `event_id`         | `varchar(64)`   | not null, `UNIQUE (event_id, seat_id)` |
| `seat_id`          | `varchar(64)`   | not null                               |
| `status`           | `varchar(16)`   | `AVAILABLE`, `HELD` or `SOLD`          |
| `held_by_order_id` | `uuid`          | see below                              |
| `hold_expires_at`  | `timestamptz`   | see below                              |
| `price`            | `numeric(19,4)` | greater than zero                      |
| `version`          | `bigint`        | optimistic lock, starts at 0           |

The status decides which of the two nullable columns are filled. One check constraint enforces it, so the database cannot hold an invalid state. A status that is not one of the three matches none of the rows below and is rejected too.

| Status      | `held_by_order_id` | `hold_expires_at` |
|:------------|:-------------------|:------------------|
| `AVAILABLE` | null               | null              |
| `HELD`      | set                | set               |
| `SOLD`      | set                | null              |

The database clock (`now()`) decides every hold and every expiry. The partial index `idx_seat_inventory_held_expiry` is described under Indexes.

### Sample seats

The changeset `004-sample-seats` creates the event `evt-demo` with the seats `A-1` to `A-20`. Each seat is `AVAILABLE` and costs `49.9000`. It has the Liquibase context `local`, so only the `local` profile runs it. A seat that exists already is skipped, so a database with hand-made seats still starts.

| Profile   | Liquibase context | Sample seats |
|:----------|:------------------|:-------------|
| `local`   | `local`           | yes          |
| `test`    | `default`         | no           |
| (default) | `default`         | no           |

Liquibase runs a changeset with a context also when the run has no context at all. So `application.yml` sets the context `default`, and the `local` profile replaces it.

### Outbox table

`outbox_event` in `inventory_db`, `order_db` and `payment_db`, created by the changeset `002-outbox-event` of each service ([ADR-003](adr/ADR-003-outbox-and-inbox.md)).

| Column         | Type           | Rule                           |
|:---------------|:---------------|:-------------------------------|
| `id`           | `uuid`         | primary key                    |
| `topic`        | `varchar(128)` | not null                       |
| `message_key`  | `varchar(128)` | not null, the order id         |
| `payload`      | `jsonb`        | not null, the envelope as JSON |
| `created_at`   | `timestamptz`  | not null, set by the database  |
| `published_at` | `timestamptz`  | null until the message is sent |

`OutboxWriter` writes a row. It needs a transaction and throws without one, so a row exists only when the state change commits. The partial index `idx_outbox_event_unpublished` is described under Indexes.

### Inbox table

`processed_message` in `inventory_db`, `order_db` and `payment_db`, created by the changeset `003-processed-message` of each service ([ADR-003](adr/ADR-003-outbox-and-inbox.md)).

| Column         | Type           | Rule                          |
|:---------------|:---------------|:------------------------------|
| `message_id`   | `uuid`         | primary key                   |
| `consumer`     | `varchar(128)` | not null, the consumer group  |
| `processed_at` | `timestamptz`  | not null, set by the database |

`InboxGuard` inserts the message id with `ON CONFLICT DO NOTHING`. One inserted row means the first delivery. It needs a transaction and throws without one, so the row exists only when the handler commits.

### Order table

`orders` in `order_db`, created by the Liquibase changesets `001-orders` and `004-payment-completed` ([ADR-002](adr/ADR-002-orchestrated-saga.md)).

| Column                 | Type            | Rule                                |
|:-----------------------|:----------------|:------------------------------------|
| `id`                   | `uuid`          | primary key                         |
| `idempotency_key`      | `varchar(64)`   | not null, unique                    |
| `customer_id`          | `varchar(64)`   | not null                            |
| `event_id`             | `varchar(64)`   | not null                            |
| `seat_id`              | `varchar(64)`   | not null                            |
| `amount`               | `numeric(19,4)` | null or greater than zero           |
| `status`               | `varchar(32)`   | see below                           |
| `cancel_reason`        | `varchar(32)`   | see below                           |
| `payment_deadline`     | `timestamptz`   | null until the order awaits payment |
| `payment_attempts`     | `integer`       | not null, zero or more              |
| `payment_completed_at` | `timestamptz`   | null until the payment completes    |
| `version`              | `bigint`        | optimistic lock, starts at 0        |

One check constraint ties the amount and the reason to the status, so the database cannot hold an invalid state:

| Status             | `amount`     | `cancel_reason`                |
|:-------------------|:-------------|:-------------------------------|
| `PENDING`          | null         | null                           |
| `AWAITING_PAYMENT` | set          | null                           |
| `CONFIRMED`        | set          | null                           |
| `CANCELLED`        | null or set  | one of the five reason codes   |

The reason codes are `SEAT_UNAVAILABLE`, `PAYMENT_DECLINED`, `PAYMENT_UNRESOLVED`, `HOLD_EXPIRED` and `SEAT_LOST`. The index on `payment_deadline` described under Indexes is created by the changeset `005-payment-deadline-index`. A second check says that a `PENDING` order has no `payment_completed_at`. A cancelled order can have one: the payment completed before the order was cancelled.

The entity `Order` allows only the changes of the order state machine above:

| Method                       | From                                               | To                 |
|:-----------------------------|:---------------------------------------------------|:-------------------|
| `awaitPayment(amount, time)` | `PENDING`                                          | `AWAITING_PAYMENT` |
| `confirm()`                  | `AWAITING_PAYMENT`                                 | `CONFIRMED`        |
| `cancel(reason)`             | `PENDING`, `AWAITING_PAYMENT`                      | `CANCELLED`        |
| `markPaymentCompleted(time)` | `AWAITING_PAYMENT`                                 | no change of state |
| `retryPayment(time)`         | `AWAITING_PAYMENT`, no mark, fewer than 3 attempts | no change of state |

Any other change throws `IllegalStateException` and leaves the order unchanged. `awaitPayment` stores the amount and the payment deadline and sets the attempts to 1. `CONFIRMED` and `CANCELLED` are final. `markPaymentCompleted` keeps the first time and changes no state. `retryPayment` adds one attempt and sets the new deadline.

### Payment table

`payment` in `payment_db`, created by the Liquibase changeset `001-payment` ([ADR-004](adr/ADR-004-payment-timeout.md)).

| Column               | Type            | Rule                         |
|:---------------------|:----------------|:-----------------------------|
| `id`                 | `uuid`          | primary key                  |
| `payment_request_id` | `uuid`          | not null, unique             |
| `order_id`           | `uuid`          | not null                     |
| `amount`             | `numeric(19,4)` | see below                    |
| `status`             | `varchar(16)`   | one of the four statuses     |
| `created_at`         | `timestamptz`   | not null                     |
| `updated_at`         | `timestamptz`   | not null                     |
| `version`            | `bigint`        | optimistic lock, starts at 0 |

In the saga the payment request id equals the order id, but the table does not require it. One check constraint ties the amount to the status, so the database cannot hold an invalid state:

| Status      | `amount`                                         |
|:------------|:-------------------------------------------------|
| `CHARGED`   | greater than zero                                |
| `DECLINED`  | greater than zero                                |
| `REFUNDED`  | greater than zero                                |
| `CANCELLED` | none, a cancel can arrive before any charge      |

The entity `Payment` allows only these changes:

| Method           | From      | To          |
|:-----------------|:----------|:------------|
| `charged(...)`   | new       | `CHARGED`   |
| `declined(...)`  | new       | `DECLINED`  |
| `cancelled(...)` | new       | `CANCELLED` |
| `refund(time)`   | `CHARGED` | `REFUNDED`  |

Any other change throws `IllegalStateException` and leaves the payment unchanged. `DECLINED`, `REFUNDED` and `CANCELLED` are final. A creation sets `created_at` and `updated_at`, and a change sets `updated_at`, from the instant that the caller passes. `PaymentHandler` creates and refunds payments (see Payment handler and Payment cancel).

## Seat rules

### Hold

`SeatService.hold` in `inventory-service` returns `Held` (price and expiry) or `Rejected` with the reason `SEAT_UNAVAILABLE` or `SEAT_NOT_FOUND` ([ADR-001](adr/ADR-001-seat-hold.md)). One conditional update in PostgreSQL decides. It uses the database clock, and the hold lasts `inventory.hold.duration` (default 10 minutes).

| Seat when the order asks              | Result                                                     |
|:--------------------------------------|:-----------------------------------------------------------|
| `AVAILABLE`                           | `Held`. The seat becomes `HELD` for the order              |
| `HELD`, hold expired                  | `Held`. The seat passes to the asking order                |
| `HELD` by the same order, not expired | `Held` with the existing price and expiry. Nothing changes |
| `HELD` by another order, not expired  | `Rejected(SEAT_UNAVAILABLE)`                               |
| `SOLD`                                | `Rejected(SEAT_UNAVAILABLE)`                               |
| not found                             | `Rejected(SEAT_NOT_FOUND)`                                 |

A seat that becomes available between the update and the read is reported as `SEAT_UNAVAILABLE`. The order can ask again.

### Redis gate

Before the database update, `RedisHoldGate` tells the hold to proceed or to stop ([ADR-001](adr/ADR-001-seat-hold.md)). The gate only saves database calls. The database still decides.

| Situation                           | Decision                                         |
|:------------------------------------|:-------------------------------------------------|
| no key for the seat                 | set the key, proceed                             |
| key with the same order's id        | proceed                                          |
| key with another order's id         | reject with `SEAT_UNAVAILABLE`, no database call |
| Redis fails or times out            | skip the gate, log a warning, proceed            |
| `inventory.hold.gate.enabled=false` | skip the gate, proceed                           |

The key is `hold:{eventId}:{seatId}`. Its value is the order id and its TTL is the hold duration. When the database rejects a hold, the gate deletes the key only if its value is the order's own id.

Redis commands time out after 500 ms. `SeatService.hold` keeps no database transaction open while it waits for Redis.

### Confirm

`SeatService.confirm` returns `Confirmed` or `Failed` with the reason `HOLD_NOT_FOUND` or `SEAT_TAKEN` ([ADR-001](adr/ADR-001-seat-hold.md)).

| Seat when the order confirms        | Result                                                      |
|:------------------------------------|:------------------------------------------------------------|
| `HELD` by the order, expired or not | `Confirmed`. The seat becomes `SOLD`, the expiry is cleared |
| `SOLD` to the order                 | `Confirmed`. Nothing changes                                |
| `HELD` or `SOLD` by another order   | `Failed(SEAT_TAKEN)`                                        |
| `AVAILABLE`                         | `Failed(HOLD_NOT_FOUND)`                                    |
| not found                           | `Failed(HOLD_NOT_FOUND)`                                    |

A hold that has expired but was not released yet can still be confirmed. A paid order keeps its seat unless someone else took it (ADR-002, step 4a).

### Release

`SeatService.release` returns nothing.

| Seat when the order releases | Result                                                     |
|:-----------------------------|:-----------------------------------------------------------|
| `HELD` by the order          | The seat becomes `AVAILABLE`. Order and expiry are cleared |
| any other state or not found | Nothing changes                                            |

After the database step, the gate deletes the Redis key of the order, only when its value is the order's own id.

### Repeated requests

Hold, confirm and release are safe to repeat. A second request of the same order returns the same result and changes nothing, also when both requests arrive at the same moment. The seat version goes up once per change, not once per request.

The inbox drops a repeated message before it reaches these operations (see Command handler, [ADR-003](adr/ADR-003-outbox-and-inbox.md)).

### Concurrent changes

Confirm and release load the seat and save it with the version check. When another change got there first, for example a new hold or the expiry job, the save fails. The operation starts again in a new transaction and sees the new state, so the rules above apply to it. After 3 attempts it throws `SeatConflictException` and the seat is unchanged.

### Transactions

`SeatSteps` holds the database part of hold, confirm and release. A step requires an open transaction and does not retry. `SeatService` opens a new transaction for each attempt with `TransactionAttempts` and tries at most 3 times on a version conflict.

The Redis gate stays outside of the transaction. A hold asks the gate before the transaction. A release tells the gate after the commit.

`SeatCommandHandler` uses the same steps inside its own transaction, together with the inbox row and the outbox row (see Command handler).

### Expiry

`SeatService.expireOverdueHolds` returns the holds it expired: order id, event id and seat id ([ADR-001](adr/ADR-001-seat-hold.md)). `HoldExpiryJob` runs it every `inventory.hold.expiry.interval` (default 30 s) and logs how many holds expired. `inventory.hold.expiry.enabled=false` turns the job off.

| Seat when the job runs | Result                                                     |
|:-----------------------|:-----------------------------------------------------------|
| `HELD`, hold expired   | `AVAILABLE`. Order and expiry are cleared, version + 1     |
| `HELD`, not expired    | Unchanged                                                  |
| `SOLD` or `AVAILABLE`  | Unchanged                                                  |

One statement does the work and uses the index of held seats. Two runs at the same time never expire the same hold twice. A seat with an expired hold can already be held by another order before the job runs. The Redis key needs no delete: it expires with the hold.

Each expired hold also writes a `SeatHoldExpired` event to the outbox, in the same transaction as the update ([ADR-003](adr/ADR-003-outbox-and-inbox.md)). The topic is `inventory.events`, the key is the order id and every event gets a new correlation id. When the transaction rolls back, the seat change and the rows roll back together.

The outbox poller sends the rows to Kafka (see Outbox flow).

### Confirm and expiry at the same time

A confirm and the expiry job can reach the same seat at the same moment. Exactly one of them wins:

| Winner  | Seat afterwards   | Confirm returns          |
|:--------|:------------------|:-------------------------|
| confirm | `SOLD`, no expiry | `Confirmed`              |
| the job | `AVAILABLE`       | `Failed(HOLD_NOT_FOUND)` |

When the job commits between the load and the save of the confirm, the save fails on the version. The confirm starts again, sees `AVAILABLE` and returns `Failed(HOLD_NOT_FOUND)`. A seat is never `SOLD` with an expiry: the check constraint of the seat table rejects it.

## Outbox flow

A service writes a message as a row of `outbox_event`, in the transaction of the state change. A poller sends the rows to Kafka afterwards ([ADR-003](adr/ADR-003-outbox-and-inbox.md), [ADR-008](adr/ADR-008-messaging-infrastructure.md)). All three services have this flow.

```mermaid
flowchart TD
    change["State change and outbox row<br/>in one transaction"]
    table[("outbox_event")]
    poller["OutboxPoller"]
    kafka[("Kafka topic")]

    change --> table
    table -->|"unpublished rows"| poller
    poller -->|"send, wait for the ack"| kafka
    poller -->|"mark as published"| table
```

The poller runs every 500 ms in one transaction:

1. It selects up to 100 unpublished rows with `FOR UPDATE SKIP LOCKED`, ordered by `created_at`.
2. It sends each row in that order and waits up to 10 seconds for the acknowledgement.
3. It marks the acknowledged rows as published and commits.

When a send fails, the poller stops. The rows that were acknowledged are marked as published. The failed row and the rows after it stay unpublished and the next run starts with them, so the order of the messages for one key is kept. A crash between a send and the commit can send a row twice. The inbox of the consumer drops the repeat.

Two pollers at the same time never take the same row, because locked rows are skipped. The project runs one instance of each service, so the order per key holds.

A cleanup deletes published rows older than 7 days, once an hour. It never deletes an unpublished row.

`<service>` is `inventory`, `order` or `payment`.

| Setting                                  | Default | Meaning                      |
|:-----------------------------------------|:--------|:-----------------------------|
| `<service>.outbox.poller.enabled`        | `true`  | Run the poller               |
| `<service>.outbox.poller.interval`       | `500ms` | Wait between two runs        |
| `<service>.outbox.poller.send-timeout`   | `10s`   | Wait for one acknowledgement |
| `<service>.outbox.cleanup.enabled`       | `true`  | Run the cleanup              |
| `<service>.outbox.cleanup.interval`      | `1h`    | Wait between two runs        |
| `<service>.outbox.cleanup.retention`     | `7d`    | Age of the rows that go      |

The producer uses `acks=all` and idempotence. A broker that is down delays a run by a few seconds and loses no row: `max.block.ms` is 5 s, the request timeout 10 s and the delivery timeout 15 s. inventory-service writes to `inventory.events`. order-service writes to `inventory.commands` and `payment.commands`. payment-service writes to `payment.events`. Each topic has 3 partitions. The `test` profile turns off the jobs and the creation of topics.

## Command handler

`SeatCommandHandler.handle` turns an inventory command into a seat change and an event ([ADR-008](adr/ADR-008-messaging-infrastructure.md)). The Kafka listener calls it (see Kafka consumer).

| Command              | Seat change | Event                                  |
|:---------------------|:------------|:---------------------------------------|
| `HoldSeatCommand`    | hold        | `SeatHeld` or `SeatHoldRejected`       |
| `ConfirmSeatCommand` | confirm     | `SeatConfirmed` or `SeatConfirmFailed` |
| `ReleaseSeatCommand` | release     | none                                   |

Each attempt is one transaction: the inbox insert, the seat step and the outbox row. A message whose id is in the inbox is a repeat. A repeat writes nothing and changes no seat. A version conflict rolls back the whole attempt, the inbox row included, and the attempt starts again, at most 3 times.

The events keep the correlation id of the command. Their key is the order id and their topic is `inventory.events`. A payload that inventory does not handle throws `UnsupportedMessageException` before any database work.

For a hold, the handler asks the Redis gate before the transaction. When the gate rejects, the handler writes `SeatHoldRejected(SEAT_UNAVAILABLE)` and changes no seat. The handler releases the gate key of the order after the transaction when the hold was not granted, when the message was a repeat and when the handler fails. A release command releases the key after the commit.

### Kafka consumer

`InventoryCommandListener` reads `inventory.commands` in the group `inventory-service` ([ADR-008](adr/ADR-008-messaging-infrastructure.md)). It decodes the value with `MessageCodec`, calls the handler and commits the offset by hand after the handler returns, so after the database commit.

A failing message does not block the others:

| Failure                                            | Result                              |
|:---------------------------------------------------|:------------------------------------|
| The handler fails, for example a database error    | 3 retries, 1 s apart, then `.dlt`   |
| Unknown type, invalid message, unsupported payload | `.dlt` at once, no retry            |
| The record has no value                            | `.dlt` at once, no retry            |

A record in `inventory.commands.dlt` keeps its key and its partition. Its offset is committed at once, so a restart does not send it again. A consumer group that is new reads the topic from the beginning.

While the handler runs, the correlation id of the envelope is in the logging context. The log pattern prints it in every line.

| Setting                             | Default | Meaning                            |
|:------------------------------------|:--------|:-----------------------------------|
| `inventory.consumer.enabled`        | `true`  | Start the listener                 |
| `inventory.consumer.retry-interval` | `1s`    | Wait between two tries of a record |

The service declares `inventory.commands` and `inventory.commands.dlt` with 3 partitions, so it can start before the producer. The `test` profile turns the listener off.

## Event consumers

order-service reads the events of the other services ([ADR-008](adr/ADR-008-messaging-infrastructure.md)). The saga reacts to them (see Saga).

`OrderEventListener` has two listeners in the group `order-service`: one for `inventory.events` and one for `payment.events`. Each runs on its own thread. A message goes through `InboxProcessor`. Each attempt is one transaction:

1. The message id is inserted into the inbox. A message whose id is already there is a repeat, and the handler is skipped.
2. The `OrderEventHandler` runs.
3. The transaction commits.

Two events of one order can arrive at the same moment from the two topics. When two transactions change the same order, the second one fails on the version. The whole attempt rolls back, the inbox row included, and the attempt starts again, at most 3 times. Then `OrderConflictException` goes to the error handling.

The offset is committed by hand after the transaction, also for a repeated message. A failing message does not block the others:

| Failure                                                              | Result                              |
|:---------------------------------------------------------------------|:------------------------------------|
| The handler fails, for example a database error                      | 3 retries, 1 s apart, then `.dlt`   |
| Unknown type, invalid message, unsupported payload, unknown order id | `.dlt` at once, no retry            |
| The record has no value                                              | `.dlt` at once, no retry            |

A record in `inventory.events.dlt` or `payment.events.dlt` keeps its key and its partition, and its offset is committed at once. While the handler runs, the correlation id of the envelope is in the logging context and in every log line.

| Setting                           | Default | Meaning                            |
|:----------------------------------|:--------|:-----------------------------------|
| `order.consumer.enabled`          | `true`  | Start the listeners                |
| `order.consumer.retry-interval`   | `1s`    | Wait between two tries of a record |

The service declares `inventory.events`, `payment.events` and their `.dlt` topics, and `inventory.commands` and `payment.commands`, each with 3 partitions. The `test` profile turns the listeners off.

## Order API

`POST /orders` creates an order and starts the saga with step 1. `GET /orders/{id}` reads it ([ADR-007](adr/ADR-007-order-api.md), [ADR-002](adr/ADR-002-orchestrated-saga.md)).

| Input              | Rule                                  |
|:-------------------|:--------------------------------------|
| `Idempotency-Key`  | Header. Required. 1 to 64 characters. |
| `X-Customer-Id`    | Header. Required. 1 to 64 characters. |
| `X-Correlation-Id` | Header. Optional. See below.          |
| `eventId`          | Body. Required. 1 to 64 characters.   |
| `seatId`           | Body. Required. 1 to 64 characters.   |

In one transaction, `OrderService` inserts the order as `PENDING` and writes `HoldSeatCommand` to the outbox with the order id as key. The answer is `202 Accepted` with the header `Location: /orders/{id}` and the body `{"orderId": "..."}`. The client reads the state later.

The unique key of the order decides which request creates the order:

| Request                                  | Answer                    |
|:-----------------------------------------|:--------------------------|
| New key                                  | `202`, a new order        |
| Known key, same customer, event and seat | `202`, the same order id  |
| Known key, other customer, event or seat | `422`, nothing is created |

Requests with the same key at the same moment: one insert wins. The others fail on the unique key, read the stored order in a new transaction and answer as for a known key. A repeated request writes no second command.

The correlation id comes from the filter (see Correlation id). It becomes the correlation id of `HoldSeatCommand`.

Every error is a `ProblemDetail` (`application/problem+json`) from `ApiExceptionHandler`:

| Status | Cause                                         |
|:-------|:----------------------------------------------|
| `400`  | Missing or invalid header or body, invalid id |
| `401`  | Missing or wrong internal secret              |
| `404`  | The order id is not known                     |
| `405`  | The method is not allowed for the path        |
| `415`  | The content type is not JSON                  |
| `422`  | The key was used before with another request  |
| `500`  | Unexpected error, no internal details         |

The exception of a `500` goes to the log.

### Read an order

`GET /orders/{id}` answers `200` with the stored state:

| Field          | Value                                 |
|:---------------|:--------------------------------------|
| `orderId`      | The id of the order                   |
| `status`       | One of the four states                |
| `cancelReason` | `null` unless the order is cancelled  |
| `eventId`      | As in the request                     |
| `seatId`       | As in the request                     |
| `amount`       | `null` until the order awaits payment |

A field without a value is `null`. An unknown id answers `404` and an id that is not a UUID answers `400`. Nothing checks who reads an order yet (see Known limitations in the README).

### Correlation id

`CorrelationIdFilter` runs first for every request. It takes `X-Correlation-Id` when the value has 1 to 64 visible ASCII characters and creates a new id otherwise. Then it:

1. puts the id in the logging context, and the log pattern prints it in every line,
2. sets the id as the `X-Correlation-Id` header of the response, an error response too,
3. gives the id to the controller as a request attribute, and `POST /orders` writes it into `HoldSeatCommand`,
4. removes the id from the logging context when the request ends.

The id then travels in the envelope of every message. A listener puts the id of the envelope in the logging context while it handles the message. So one id connects a request, its messages and its log lines.

### OpenAPI description

`GET /v3/api-docs` serves the OpenAPI description of order-service as JSON. It comes from springdoc 3.2.0 ([ADR-005](adr/ADR-005-scope-and-platform.md)). The artifact is `springdoc-openapi-starter-webmvc-api`: the description only, there is no Swagger UI.

The annotations on `OrderController` describe each operation, its parameters and its answers. The errors are `application/problem+json` with the schema `ProblemDetail`. The answers `405`, `415` and `500` are the same `ProblemDetail` and are not listed for each operation.

The filter reads `X-Correlation-Id`, not the controller. So `OpenApiConfiguration` adds it to every operation as an optional header and to every response as a response header.

Two settings keep the description exact:

- `springdoc.swagger-ui.enabled` is `false`.
- `springdoc.override-with-generic-response` is `false`, so the answers come only from the annotations.

The actuator still exposes only `health`.

## Saga

`OrderSaga` is the only `OrderEventHandler` ([ADR-002](adr/ADR-002-orchestrated-saga.md)). It runs inside the transaction of `InboxProcessor`, so the order change, the command in the outbox and the inbox row commit together or not at all. It finds the order by the order id of the payload.

| Event                               | Order change                  | Command                 |
|:------------------------------------|:------------------------------|:------------------------|
| `SeatHeld` (2)                      | `AWAITING_PAYMENT`            | `ProcessPaymentCommand` |
| `SeatHoldRejected` (2a)             | `CANCELLED(SEAT_UNAVAILABLE)` | none                    |
| `PaymentCompleted` (3)              | payment mark                  | `ConfirmSeatCommand`    |
| `PaymentCompleted`, order cancelled | none                          | `CancelPaymentCommand`  |
| `PaymentDeclined` (3a)              | `CANCELLED(PAYMENT_DECLINED)` | `ReleaseSeatCommand`    |
| `SeatConfirmed` (4)                 | `CONFIRMED`                   | none                    |
| `SeatConfirmFailed` (4a)            | `CANCELLED(SEAT_LOST)`        | `CancelPaymentCommand`  |
| `SeatHoldExpired` (5)               | `CANCELLED(HOLD_EXPIRED)`     | `CancelPaymentCommand`  |
| `PaymentCancelled`                  | none                          | none                    |

On `SeatHeld` the price becomes the amount, the payment deadline is one timeout ahead (30 seconds by default) and the attempts are 1. The payment request id is the order id. The commands keep the correlation id of the event and use the order id as key. `ProcessPaymentCommand` and `CancelPaymentCommand` go to `payment.commands`, `ConfirmSeatCommand` and `ReleaseSeatCommand` go to `inventory.commands`.

`SeatHeld` and `SeatHoldRejected` need a `PENDING` order. `PaymentDeclined`, `SeatConfirmed`, `SeatConfirmFailed` and `SeatHoldExpired` need an order that is `AWAITING_PAYMENT`. `PaymentCompleted` needs an `AWAITING_PAYMENT` order too, except for a cancelled one (see below). A message that does not fit the state of the order changes nothing, writes no command and logs a warning. The message still counts as processed.

The first `PaymentCompleted` of an `AWAITING_PAYMENT` order records the time in `payment_completed_at` and sends `ConfirmSeatCommand`. A second `PaymentCompleted` for the same order, for example the stored result that payment-service publishes again after a retry, finds the mark and changes nothing.

A `PaymentCompleted` for a `CANCELLED` order sends `CancelPaymentCommand` (the payment request id is the order id), so the customer is refunded. For a `CONFIRMED` order it changes nothing: a repeated result must never refund an order that is paid and confirmed. `PaymentCancelled` is logged and changes nothing.

`SeatConfirmFailed` means that the seat was taken after the hold expired. The order sends `CancelPaymentCommand`, so the customer is refunded, and ends `CANCELLED(SEAT_LOST)`. `SeatHoldExpired` ends the order `CANCELLED(HOLD_EXPIRED)` and sends `CancelPaymentCommand` only while the payment has not completed. After the payment completed, `ConfirmSeatCommand` is on its way and the late confirm of [ADR-001](adr/ADR-001-seat-hold.md) decides: the `SeatHoldExpired` is ignored with a warning and the order waits for `SeatConfirmed` or `SeatConfirmFailed`. The commands keep the correlation id of the event.

Two cases are errors and the record goes to the dead-letter topic without retries:

| Case                                     | Exception                     |
|:-----------------------------------------|:------------------------------|
| The order id of the payload is not known | `UnknownOrderException`       |
| The service does not handle the payload  | `UnsupportedMessageException` |

Both roll back the transaction, so no inbox row stays.

### Payment retry

When no payment reply arrives, the charge may or may not have happened ([ADR-004](adr/ADR-004-payment-timeout.md)). `PaymentRetryJob` runs every 5 seconds and calls `PaymentRetry` (step 3b). The job finds orders that are:

- `AWAITING_PAYMENT`,
- past their `payment_deadline`,
- without a payment mark, and
- with fewer than 3 attempts.

It takes at most 50 orders in a run, the oldest deadline first. Each order runs in a transaction of its own: the order adds one attempt and sets the deadline one timeout ahead, and the same `ProcessPaymentCommand` goes to the outbox. The payment request id is the order id and the amount is the same, so payment-service answers with the stored result. The command has a new correlation id. So an order is tried at most 3 times.

The list of orders can be out of date. Inside the transaction the order is loaded again and checked again. When another change of the order got there first, for example a `PaymentCompleted` or a second run of the job, the save fails on the version, the attempt rolls back and the order is checked again. A paid order is left alone, and an order that was retried already is not due any more. A failing order does not stop the others.

After the third attempt the payment is still unknown. The job also takes orders that are `AWAITING_PAYMENT`, past their deadline, without a payment mark and with 3 attempts. In one transaction it writes `ReleaseSeatCommand` (to `inventory.commands`) and `CancelPaymentCommand` (to `payment.commands`) and sets `CANCELLED(PAYMENT_UNRESOLVED)`. The commands use the order id as key and carry one new correlation id. When one of them cannot be written, the cancel is rolled back too.

A `PaymentCompleted` that arrives at the same moment is decided by the version of the order. When the payment wins, the order is marked, `ConfirmSeatCommand` is sent and the job skips the order. When the job wins, the `PaymentCompleted` meets the late rule: it sends `CancelPaymentCommand` again. The cancel is idempotent in payment-service, so the charge that may exist is refunded and no charge remains.

| Setting                        | Default | Meaning                              |
|:-------------------------------|:--------|:-------------------------------------|
| `order.payment-retry.enabled`  | `true`  | Run the job                          |
| `order.payment-retry.interval` | `5s`    | Wait between two runs                |
| `order.payment-retry.timeout`  | `30s`   | Time to the deadline of each attempt |

The saga uses the same timeout for the first deadline. The `test` profile turns the job off.

### Flow test

`OrderFlowKafkaTest` runs order-service with PostgreSQL and a real Kafka broker. The other services are not in this test. A test consumer reads `inventory.commands` and `payment.commands` with `MessageCodec` and answers like them. The seat id chooses the answers:

| Seat id      | Answers of the test consumer                    |
|:-------------|:------------------------------------------------|
| any other    | `SeatHeld`, `PaymentCompleted`, `SeatConfirmed` |
| `TAKEN`      | `SeatHoldRejected(SEAT_UNAVAILABLE)`            |
| `DECLINED`   | `SeatHeld`, `PaymentDeclined`                   |
| `NO_PAYMENT` | `SeatHeld`, no answer to the payment            |
| `DUPLICATED` | every answer twice, with the same message id    |

The orders end `CONFIRMED`, `CANCELLED(SEAT_UNAVAILABLE)` and `CANCELLED(PAYMENT_DECLINED)`, or stay `AWAITING_PAYMENT`. With every event twice an order still writes one command for each step. The same `Idempotency-Key` twice sends one `HoldSeatCommand`. This is a part of required test 10. The compensation paths are tested in System tests.

## Payment consumer

payment-service reads the commands of order-service from `payment.commands` ([ADR-008](adr/ADR-008-messaging-infrastructure.md)). `PaymentHandler` handles `ProcessPaymentCommand` and `CancelPaymentCommand` (see Payment handler and Payment cancel).

`PaymentCommandListener` reads the topic in the group `payment-service` and calls `InboxProcessor`. Each attempt is one transaction with the inbox insert and a call to the `PaymentCommandHandler`. A message whose id is already in the inbox is a repeat and skips the handler.

Two transactions can conflict on one payment: on its version, or on the unique `payment_request_id` when two commands with the same key arrive together. In both cases the whole attempt rolls back, the inbox row included, and a new attempt starts, at most 3 times. The new attempt finds the stored payment. Then `PaymentConflictException` goes to the error handling. A violation of any other constraint is not retried.

The offset is committed by hand after the transaction, also for a repeated message. A failing message does not block the others:

| Failure                                                              | Result                              |
|:---------------------------------------------------------------------|:------------------------------------|
| The handler fails, for example a database error                      | 3 retries, 1 s apart, then `.dlt`   |
| Unknown type, invalid message, unsupported payload                   | `.dlt` at once, no retry            |
| The record has no value                                              | `.dlt` at once, no retry            |

A record in `payment.commands.dlt` keeps its key and its partition, and its offset is committed at once. While the handler runs, the correlation id of the envelope is in the logging context and in every log line.

| Setting                           | Default | Meaning                            |
|:----------------------------------|:--------|:-----------------------------------|
| `payment.consumer.enabled`        | `true`  | Start the listener                 |
| `payment.consumer.retry-interval` | `1s`    | Wait between two tries of a record |

The service declares `payment.commands` and `payment.commands.dlt`, and `payment.events`, each with 3 partitions. The `test` profile turns the listener off.

### Payment handler

`PaymentHandler` handles `ProcessPaymentCommand` ([ADR-004](adr/ADR-004-payment-timeout.md)). Each attempt is one transaction: the inbox insert, the payment row and the outbox row. The events keep the correlation id of the command, use the order id as key and go to `payment.events`.

A known `payment_request_id` charges nothing and publishes the stored result again:

| Stored status           | Event                                         |
|:------------------------|:----------------------------------------------|
| `CHARGED`               | `PaymentCompleted`                            |
| `DECLINED`              | `PaymentDeclined`, reason `CARD_DECLINED`     |
| `REFUNDED`, `CANCELLED` | `PaymentDeclined`, reason `REQUEST_CANCELLED` |

The amount of a repeated command is ignored. A new key follows the simulator mode:

| Mode            | Payment    | Event              |
|:----------------|:-----------|:-------------------|
| `SUCCESS`       | `CHARGED`  | `PaymentCompleted` |
| `DECLINE`       | `DECLINED` | `PaymentDeclined`  |
| `LOST_RESPONSE` | `CHARGED`  | none               |
| `NO_REPLY`      | `CHARGED`  | none               |

With `LOST_RESPONSE` the next command with the same key publishes the stored result. With `NO_REPLY` no command publishes anything. The mode is the setting `payment.simulator.mode` (environment variable `PAYMENT_SIMULATOR_MODE`, default `SUCCESS`). An invalid value stops the start.

Two commands with the same key at the same moment create one payment: the unique key decides, the loser rolls back and its new attempt finds the stored payment.

### Payment cancel

`PaymentHandler` handles `CancelPaymentCommand` under the same transaction rule ([ADR-004](adr/ADR-004-payment-timeout.md)). The answer is `PaymentCancelled`, with the correlation id of the command and the order id as key. It is the same in every simulator mode.

| Stored status | Change                  | Outcome     |
|:--------------|:------------------------|:------------|
| `CHARGED`     | `REFUNDED`              | `REFUNDED`  |
| none          | recorded as `CANCELLED` | `CANCELLED` |
| `REFUNDED`    | none                    | `REFUNDED`  |
| `CANCELLED`   | none                    | `CANCELLED` |
| `DECLINED`    | none                    | `CANCELLED` |

A repeated cancel repeats its outcome. A `DECLINED` payment has no charge, so its outcome is `CANCELLED`. After a refund or a cancel, a `ProcessPaymentCommand` with the same key charges nothing (see Payment handler).

When two transactions change one payment, for example two cancels, or a cancel and a charge with the same key, the version or the unique key decides. The loser rolls back and its new attempt finds the stored payment.

## API gateway

`api-gateway` is the entry point of the system ([ADR-009](adr/ADR-009-api-gateway.md)). It is a Spring Cloud Gateway server on WebFlux, port 8080. It has no database and no business logic: routes, filters and settings only.

The image is built from `api-gateway/Dockerfile` like the other services: a build stage with the Maven cache, a runtime stage as a non-root user, port 8080 and a health check on `/actuator/health`. The `local` profile reads the settings from `.env`.

```mermaid
flowchart LR
    client([client]) --> gateway["api-gateway :8080"]
    gateway -->|"/api/orders/**"| order["order-service :8081"]
```

One route sends `/api/orders/**` to order-service, for the methods `GET` and `POST`:

| Client request         | Request to order-service |
|:-----------------------|:-------------------------|
| `POST /api/orders`     | `POST /orders`           |
| `GET /api/orders/{id}` | `GET /orders/{id}`       |

The prefix `/api` is removed. The method, the query, the body and the headers pass, and so does the answer. Only the `Location` header of the `202` changes: order-service answers `/orders/{id}` and the gateway answers `/api/orders/{id}`. The target is the setting `gateway.routes.order.uri` (environment variable `ORDER_SERVICE_URI`, default `http://localhost:8081`).

Any other path or method has no route and answers `404`. inventory-service and payment-service have no route. The gateway exposes only `/actuator/health`.

### Correlation id

`CorrelationIdFilter` is a `WebFilter` that runs first for every request, also for a path without a route and for the health endpoint. It takes `X-Correlation-Id` when the value has 1 to 64 visible ASCII characters, the rule of order-service, and creates a UUID otherwise. Then it:

1. sends exactly one value of the header to the downstream server,
2. sets the id as the header of the answer just before the answer is sent, so an error answer has it too and a header of the downstream answer is replaced,
3. puts the id in the Reactor context,
4. writes one log line for the request: method, path, status and the time until the answer starts.

The logging context of a thread is not enough in reactive code, because a request changes threads. So the module registers the logging context in the context propagation of Micrometer, and the setting `spring.reactor.context-propagation=auto` copies the id from the Reactor context to the logging context while an operator runs. The log line of the request also sets the id itself around the call. The log pattern is the one of the services.

### Internal secret

The gateway adds the header `X-Internal-Secret` to every request that it sends to order-service. The value is the setting `gateway.internal-secret` (environment variable `INTERNAL_SECRET`). `InternalSecretFilter` of the gateway sets the header, so a value of the client is replaced, and the gateway does not start with an empty value.

order-service has a filter with the setting `order.security.internal-secret`. It runs right after the correlation id filter and requires the header on every path except `/actuator/health`. A missing or wrong value answers `401` in the error format of [ADR-007](adr/ADR-007-order-api.md), with the correlation id. The comparison is made on the digests of both values, so it takes the same time for every value. An empty setting turns the check off, for the tests and for a local run without the gateway, and order-service logs a warning at the start.

inventory-service and payment-service have no HTTP API except the health endpoint, so they need no secret.

### Rate limit

The route has the filter `RequestRateLimiter` with the Redis rate limiter, a token bucket in a Lua script ([ADR-009](adr/ADR-009-api-gateway.md)). `CustomerKeyResolver` makes the key:

| Request                                | Key                        |
|:---------------------------------------|:---------------------------|
| `X-Customer-Id` of 1 to 64 characters  | `customer:<value>`         |
| No header, a blank one or a longer one | `address:<client address>` |
| The limit is turned off                | no key, the request passes |

A request over the limit answers `429` in the error format of [ADR-007](adr/ADR-007-order-api.md). The limiter adds its headers (`X-RateLimit-Remaining`, `X-RateLimit-Replenish-Rate`, `X-RateLimit-Burst-Capacity`, `X-RateLimit-Requested-Tokens`) to every answer of the route. The health endpoint and a path without a route are not limited.

| Setting                               | Default | Meaning                   |
|:--------------------------------------|:--------|:--------------------------|
| `gateway.rate-limit.enabled`          | `true`  | Turn the limit on or off  |
| `gateway.rate-limit.replenish-rate`   | `5`     | Requests a second         |
| `gateway.rate-limit.burst-capacity`   | `10`    | Requests at once          |
| `gateway.rate-limit.warning-interval` | `30s`   | Time between two warnings |

When Redis is not available the requests pass, with `X-RateLimit-Remaining: -1`, and the gateway logs one warning in the warning interval. The Redis client has timeouts of 500 ms, so a stopped Redis does not hold a request. Redis is not part of the health of the gateway. The `test` profile turns the limit off.

### Errors

When the downstream server is down or slow, the client gets an answer in the error format of [ADR-007](adr/ADR-007-order-api.md), with the correlation id. The body is made from the status only. The message of the exception, a host name, a port and a stack trace go to the log, never to the client.

| Case                                           | Status |
|:-----------------------------------------------|:-------|
| The downstream server refuses the connection   | `503`  |
| A connect timeout or a response timeout passes | `504`  |
| The connection closes or another network error | `502`  |
| No route matches                               | `404`  |
| The rate limit is reached                      | `429`  |
| Another error of the gateway                   | `500`  |

A status of the downstream server passes unchanged, also an error status. The error is found in the whole chain of causes, and a network cause wins over a wrapper with another status.

| Setting                     | Default | Meaning                     |
|:----------------------------|:--------|:----------------------------|
| `gateway.timeouts.connect`  | `2s`    | Time to open the connection |
| `gateway.timeouts.response` | `10s`   | Time to wait for the answer |

## System tests

The module `system-tests` runs the three services and the gateway in containers and tests the flows across them. The services cannot run in one JVM test, because their resources have the same names.

`SystemStack` starts these containers on one network:

- PostgreSQL (`postgres`) with the three databases, created after the start.
- Redis (`redis`) and Kafka (`kafka`, the services use `kafka:9093`).
- `inventory-service`, `order-service`, `payment-service` and `api-gateway`, built from their Dockerfiles.

The images are built with `docker build` and the root of the repository as context, once for each run, the four in parallel. The image builder of Testcontainers cannot be used: the Dockerfiles use BuildKit cache mounts. The services run without a profile, so the Liquibase context is `default` and a test inserts its own seats.

A setting of a service is an environment variable. The name follows the rule of Spring Boot: `order.payment-retry.timeout` is `ORDER_PAYMENTRETRY_TIMEOUT`. A stack starts once for each distinct set of `Settings` and is reused by the test classes with the same set. `restart` replaces the container of one service with a new setting and leaves the others alone. The old container stops with a signal, so its Kafka consumer leaves the group at once and the new one takes the partitions in seconds. A killed container would keep them until the session timeout. The services run with a session timeout of 6 seconds in the stack.

All system tests use the set `SystemSettings.fast()`: the payment timeout is 8 seconds and the job interval 1 second, so that a scenario takes seconds instead of minutes. They share one stack.

The tests call the system through the gateway (`/api/orders`), like a client. The gateway and order-service share the internal secret of the stack, and the stack sets the rate limit of the gateway to 1000 requests a second with a burst of 2000, so the tests never meet it. A setting that the gateway reads in a placeholder of its route is given to the container in two forms of the variable name: `GATEWAY_RATELIMIT_BURSTCAPACITY` for the binding of the settings and `GATEWAY_RATE_LIMIT_BURST_CAPACITY` for the placeholder, because Spring maps the two uses differently.

`DirectAccessSystemTest` calls order-service directly: without the secret and with a wrong one it answers `401` in the error format and creates no order, with the right secret it answers normally, and the health endpoint needs no secret. It also checks that the gateway adds the secret, replaces a secret of the client and keeps the correlation id and the `Location` header on its own path.

`GatewaySystemTest` checks the gateway with the real services. An id of the client, or an id that the gateway generates, is in the answer and in the messages of the three services: 3 of order-service, 2 of inventory-service and 1 of payment-service for an order that ends `CONFIRMED`. An invalid id is replaced. A direct `POST` with a wrong secret creates no order, a secret of the client that goes through the gateway is replaced and the order is created, and the `Location` header of a `202` leads to the order.

`RateLimitSystemTest` restarts the gateway with a burst capacity of 5 and a refill of 1 a second and restores the shared value after the tests. The accepted requests of a customer are between the capacity and the capacity plus the seconds that passed plus one, the next request answers `429` with the headers of the limiter and creates no order, and another customer passes. The health endpoint is not limited.

`RedisDownSystemTest` pauses Redis with Docker. The requests pass and create orders with `X-RateLimit-Remaining: -1`. After Redis runs again the limit works again.

`HappyPathSystemTest` checks an order that ends `CONFIRMED`, the seat that is `SOLD`, one payment that is `CHARGED`, the correlation id of the request in the 6 outbox messages of the three services, and the change of one setting.

`PaymentSystemTest` tests the required tests 8 and 9. Each scenario restarts payment-service with a simulator mode, inserts its own seat and creates its own order. The test reads the order, the seat, the payment and the outbox tables of the three services:

| Mode            | Order                                            | Seat and payment                          |
|:----------------|:-------------------------------------------------|:------------------------------------------|
| `LOST_RESPONSE` | `CONFIRMED` after 2 attempts                     | seat `SOLD`, one `CHARGED` payment        |
| `NO_REPLY`      | `CANCELLED(PAYMENT_UNRESOLVED)` after 3 attempts | seat `AVAILABLE`, payment `REFUNDED`      |
| `DECLINE`       | `CANCELLED(PAYMENT_DECLINED)` after 1 attempt    | seat `AVAILABLE`, payment `DECLINED`      |

With `LOST_RESPONSE` the order sends `ProcessPaymentCommand` twice and the payment publishes one `PaymentCompleted`. With `NO_REPLY` the order sends it three times, then `ReleaseSeatCommand` and `CancelPaymentCommand`, and no charge remains.

`CompensationSystemTest` tests the other paths of the required test 10:

- **Seat lost (4a):** the payment reply comes after a retry, and the test gives the seat to another order in the database in the meantime. The confirm fails with `SEAT_TAKEN`.
- **Hold expired (5):** inventory-service runs with a hold of 6 seconds and the payment gives no reply.
- **Late payment:** the order is cancelled while its payment is charged, and the test sends a `PaymentCompleted` to `payment.events`.

### Final states

The states of the three services at the end of every path:

| Path             | Order and seat                                    | Payment            |
|:-----------------|:--------------------------------------------------|:-------------------|
| Happy path       | `CONFIRMED`, seat `SOLD`                          | `CHARGED`          |
| `LOST_RESPONSE`  | `CONFIRMED` after 2 attempts, seat `SOLD`         | `CHARGED`, one row |
| Declined (3a)    | `CANCELLED(PAYMENT_DECLINED)`, seat `AVAILABLE`   | `DECLINED`         |
| No reply (3b)    | `CANCELLED(PAYMENT_UNRESOLVED)`, seat `AVAILABLE` | `REFUNDED`         |
| Seat lost (4a)   | `CANCELLED(SEAT_LOST)`, seat with the other order | `REFUNDED`         |
| Hold expired (5) | `CANCELLED(HOLD_EXPIRED)`, seat `AVAILABLE`       | `REFUNDED`         |
| Late payment     | `CANCELLED`, seat `AVAILABLE`                     | `REFUNDED`         |

In no path a charge remains for an order that is not confirmed.

## Decision records

| ADR                                            | Decision                                                           |
|:-----------------------------------------------|:-------------------------------------------------------------------|
| [001](adr/ADR-001-seat-hold.md)                | PostgreSQL decides who holds a seat. Redis is a gate.              |
| [002](adr/ADR-002-orchestrated-saga.md)        | order-service orchestrates the saga.                               |
| [003](adr/ADR-003-outbox-and-inbox.md)         | Outbox for publishing, inbox for repeats.                          |
| [004](adr/ADR-004-payment-timeout.md)          | A timeout is an unknown outcome. Retry with the same key.          |
| [005](adr/ADR-005-scope-and-platform.md)       | Boot 4.1, five modules, what is out of scope.                      |
| [006](adr/ADR-006-message-wire-format.md)      | Messages are JSON text with a `type` field. Fields are only added. |
| [007](adr/ADR-007-order-api.md)                | `POST /orders` answers 202. The same key returns the same order.   |
| [008](adr/ADR-008-messaging-infrastructure.md) | One outbox and inbox copy per service. Failures go to `.dlt`.      |
| [009](adr/ADR-009-api-gateway.md)              | One entry point. Internal secret, not JWT. Redis rate limit.       |
