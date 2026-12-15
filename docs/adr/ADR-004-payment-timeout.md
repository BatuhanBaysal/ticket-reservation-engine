# ADR-004: A payment timeout is an unknown outcome, not a failure

Status: Accepted (2026-11-01)

## Context

When no payment reply arrives, the charge may or may not have happened. Treating a timeout as `failed` and releasing the seat can leave a customer charged without a seat.

## Decision

**payment-service stores every request.** Table `payment`: `id`, `payment_request_id` (`UNIQUE`), `order_id`, `amount` (`NUMERIC(19, 4)`), `status`, `created_at`, `updated_at` and `version` (optimistic lock).

Statuses: `CHARGED`, `DECLINED`, `REFUNDED`, `CANCELLED`. `CHARGED`, `DECLINED` and `REFUNDED` have an amount greater than zero. `CANCELLED` has none, because a cancel can arrive before any charge.

**Same request, same result.** A repeated `ProcessPaymentCommand` with a known `payment_request_id` charges nothing, whatever the amount of the repeated command. payment-service publishes the stored result again:

| Stored status           | Event                                         |
|:------------------------|:----------------------------------------------|
| `CHARGED`               | `PaymentCompleted`                            |
| `DECLINED`              | `PaymentDeclined`, reason `CARD_DECLINED`     |
| `REFUNDED`, `CANCELLED` | `PaymentDeclined`, reason `REQUEST_CANCELLED` |

The request is closed after a refund or a cancel, so a charge with this key is rejected.

**order-service retries with the same key.**
- When an order becomes `AWAITING_PAYMENT`, it gets `payment_deadline` one timeout ahead. The timeout is 30 s by default and a setting (`order.payment-retry.timeout`).
- A job in order-service runs every 5 s (`order.payment-retry.interval`). It finds orders that are `AWAITING_PAYMENT`, past the deadline, without a payment mark and with fewer than 3 attempts. In a transaction of its own for each order, it adds one attempt, sets the deadline one timeout ahead and sends the same `ProcessPaymentCommand` again with a new correlation id. A conflict with another change of the order rolls the attempt back and the order is checked again, so a paid order is left alone.
- Maximum 3 attempts. Total wait is about 90 s, inside the 10-minute hold.
- After 3 attempts with no reply: send `ReleaseSeatCommand` and `CancelPaymentCommand`. Set `CANCELLED(PAYMENT_UNRESOLVED)`.

**`CancelPaymentCommand` is idempotent:**

| Stored status                       | Result                                                        |
|:------------------------------------|:--------------------------------------------------------------|
| `CHARGED`                           | Refund. Status `REFUNDED`.                                    |
| none                                | Record `CANCELLED`. A later charge with this key is rejected. |
| `DECLINED`, `REFUNDED`, `CANCELLED` | No change.                                                    |

payment-service answers every cancel with `PaymentCancelled`. The outcome is `REFUNDED` for a charged payment that is refunded now or before. The outcome is `CANCELLED` in the other cases, a `DECLINED` payment included, because no charge exists. A repeated cancel repeats its outcome.

**Simulator modes** (the setting `payment.simulator.mode`, not a request field):
- `SUCCESS`: charge and reply.
- `DECLINE`: record `DECLINED` and reply.
- `LOST_RESPONSE`: record `CHARGED`, do not reply on the first attempt. Reply on the next attempt with the stored result.
- `NO_REPLY`: record `CHARGED` and never reply, also not to a repeated command. It gives the case of no reply on any attempt.

The stored result wins over the mode: a known key is answered from the stored status.

## Consequences

- Test: with `LOST_RESPONSE`, the order reaches `CONFIRMED` and the charge count is 1.
- Test: with no reply on any attempt, the order is `CANCELLED(PAYMENT_UNRESOLVED)` and no charge remains.
- The "unknown outcome" is detected by the deadline job in order-service. payment-service does not publish it.
- Real payment providers need reconciliation jobs. This project has none. Listed in Known limitations.
