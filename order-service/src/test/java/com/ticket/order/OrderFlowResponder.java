package com.ticket.order;

import com.ticket.events.MessageCodec;
import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Topics;
import com.ticket.events.inventory.ConfirmSeatCommand;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.events.inventory.ReleaseSeatCommand;
import com.ticket.events.inventory.SeatConfirmed;
import com.ticket.events.inventory.SeatHeld;
import com.ticket.events.inventory.SeatHoldRejected;
import com.ticket.events.payment.PaymentCompleted;
import com.ticket.events.payment.PaymentDeclined;
import com.ticket.events.payment.ProcessPaymentCommand;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.Acknowledgment;

public class OrderFlowResponder {

    public static final String TAKEN = "TAKEN";
    public static final String DECLINED = "DECLINED";
    public static final String NO_PAYMENT = "NO_PAYMENT";
    public static final String DUPLICATED = "DUPLICATED";
    public static final BigDecimal PRICE = new BigDecimal("49.9000");

    private final MessageCodec codec;
    private final KafkaTemplate<String, String> template;
    private final Map<UUID, String> seatByOrder = new ConcurrentHashMap<>();
    private final Map<UUID, List<UUID>> sentByOrder = new ConcurrentHashMap<>();
    private final List<Seen> commands = new CopyOnWriteArrayList<>();
    private final List<String> errors = new CopyOnWriteArrayList<>();

    public OrderFlowResponder(MessageCodec codec, KafkaTemplate<String, String> template) {
        this.codec = codec;
        this.template = template;
    }

    @KafkaListener(
        id = "order-flow-responder",
        groupId = "order-flow-test",
        topics = {Topics.INVENTORY_COMMANDS, Topics.PAYMENT_COMMANDS})
    public void onCommand(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        try {
            MessageEnvelope<?> envelope = codec.fromJson(record.value());
            commands.add(new Seen(record.topic(), record.key(), envelope));
            answer(envelope);
        } catch (RuntimeException e) {
            errors.add(record.topic() + ": " + e);
        } finally {
            acknowledgment.acknowledge();
        }
    }

    public List<Seen> commandsOf(UUID orderId) {
        return commands.stream().filter(seen -> orderId.equals(seen.orderId())).toList();
    }

    public List<UUID> eventIdsOf(UUID orderId) {
        return List.copyOf(sentByOrder.getOrDefault(orderId, List.of()));
    }

    public List<String> errors() {
        return List.copyOf(errors);
    }

    private void answer(MessageEnvelope<?> command) {
        switch (command.payload()) {
            case HoldSeatCommand hold -> onHold(command, hold);
            case ProcessPaymentCommand payment -> onPayment(command, payment);
            case ConfirmSeatCommand confirm -> reply(command, Topics.INVENTORY_EVENTS, confirm.orderId(),
                MessageTypes.SEAT_CONFIRMED,
                new SeatConfirmed(confirm.orderId(), confirm.eventId(), confirm.seatId()));
            case ReleaseSeatCommand release -> { }
            default -> errors.add("Unexpected " + command.type());
        }
    }

    private void onHold(MessageEnvelope<?> command, HoldSeatCommand hold) {
        seatByOrder.put(hold.orderId(), hold.seatId());
        if (TAKEN.equals(hold.seatId())) {
            reply(command, Topics.INVENTORY_EVENTS, hold.orderId(), MessageTypes.SEAT_HOLD_REJECTED,
                new SeatHoldRejected(hold.orderId(), hold.eventId(), hold.seatId(),
                    SeatHoldRejected.SEAT_UNAVAILABLE));
            return;
        }
        reply(command, Topics.INVENTORY_EVENTS, hold.orderId(), MessageTypes.SEAT_HELD,
            new SeatHeld(hold.orderId(), hold.eventId(), hold.seatId(), PRICE, Instant.now().plusSeconds(600)));
    }

    private void onPayment(MessageEnvelope<?> command, ProcessPaymentCommand payment) {
        String seat = seatByOrder.get(payment.orderId());
        if (NO_PAYMENT.equals(seat)) {
            return;
        }
        if (DECLINED.equals(seat)) {
            reply(command, Topics.PAYMENT_EVENTS, payment.orderId(), MessageTypes.PAYMENT_DECLINED,
                new PaymentDeclined(payment.paymentRequestId(), payment.orderId(), "CARD_DECLINED"));
            return;
        }
        reply(command, Topics.PAYMENT_EVENTS, payment.orderId(), MessageTypes.PAYMENT_COMPLETED,
            new PaymentCompleted(payment.paymentRequestId(), payment.orderId(), payment.amount()));
    }

    private void reply(MessageEnvelope<?> command, String topic, UUID orderId, String type, Object payload) {
        MessageEnvelope<Object> event = MessageEnvelope.of(command.correlationId(), type, payload);
        String json = codec.toJson(event);
        List<UUID> sent = sentByOrder.computeIfAbsent(orderId, id -> new CopyOnWriteArrayList<>());
        sent.add(event.messageId());
        send(topic, orderId.toString(), json);
        if (DUPLICATED.equals(seatByOrder.get(orderId))) {
            sent.add(event.messageId());
            send(topic, orderId.toString(), json);
        }
    }

    private void send(String topic, String key, String json) {
        try {
            template.send(topic, key, json).get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while sending", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("The event was not sent", e);
        }
    }

    public record Seen(String topic, String key, MessageEnvelope<?> envelope) {

        public UUID orderId() {
            return switch (envelope.payload()) {
                case HoldSeatCommand command -> command.orderId();
                case ProcessPaymentCommand command -> command.orderId();
                case ConfirmSeatCommand command -> command.orderId();
                case ReleaseSeatCommand command -> command.orderId();
                default -> null;
            };
        }
    }
}
