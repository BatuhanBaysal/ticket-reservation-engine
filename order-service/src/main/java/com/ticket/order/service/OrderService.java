package com.ticket.order.service;

import com.ticket.events.MessageEnvelope;
import com.ticket.events.MessageTypes;
import com.ticket.events.Require;
import com.ticket.events.Topics;
import com.ticket.events.inventory.HoldSeatCommand;
import com.ticket.order.domain.Order;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final OutboxWriter outbox;
    private final TransactionTemplate transaction;

    public OrderService(OrderRepository orders, OutboxWriter outbox, PlatformTransactionManager transactionManager) {
        this.orders = orders;
        this.outbox = outbox;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    public UUID create(CreateOrderCommand command) {
        Require.notNull(command, "command");
        Optional<Order> existing = orders.findByIdempotencyKey(command.idempotencyKey());
        if (existing.isPresent()) {
            return replay(existing.get(), command);
        }
        try {
            UUID orderId = insert(command);
            LOGGER.info("Created order {}", orderId);
            return orderId;
        } catch (DataIntegrityViolationException e) {
            Order winner = orders.findByIdempotencyKey(command.idempotencyKey()).orElseThrow(() -> e);
            return replay(winner, command);
        }
    }

    public Order find(UUID orderId) {
        Require.notNull(orderId, "orderId");
        return orders.findById(orderId).orElseThrow(() -> new UnknownOrderException(orderId));
    }

    private UUID insert(CreateOrderCommand command) {
        return transaction.execute(status -> {
            Order order = orders.saveAndFlush(
                Order.pending(command.idempotencyKey(), command.customerId(), command.eventId(), command.seatId()));
            MessageEnvelope<HoldSeatCommand> hold = MessageEnvelope.of(
                command.correlationId(),
                MessageTypes.HOLD_SEAT_COMMAND,
                new HoldSeatCommand(order.getId(), order.getEventId(), order.getSeatId()));
            outbox.write(Topics.INVENTORY_COMMANDS, order.getId().toString(), hold);
            return order.getId();
        });
    }

    private static UUID replay(Order order, CreateOrderCommand command) {
        boolean sameRequest = order.getCustomerId().equals(command.customerId())
            && order.getEventId().equals(command.eventId())
            && order.getSeatId().equals(command.seatId());
        if (!sameRequest) {
            throw new IdempotencyKeyReuseException();
        }
        LOGGER.info("Repeated request for order {}", order.getId());
        return order.getId();
    }
}
