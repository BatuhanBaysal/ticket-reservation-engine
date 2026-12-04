package com.ticket.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ticket.order.domain.Order;
import com.ticket.order.messaging.outbox.OutboxWriter;
import com.ticket.order.repository.OrderRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class OrderServiceFindTest {

    private final OrderRepository orders = mock(OrderRepository.class);
    private final OrderService service =
        new OrderService(orders, mock(OutboxWriter.class), mock(PlatformTransactionManager.class));

    @Test
    void returnsTheOrder() {
        Order order = Order.pending("key-1", "cust-1", "evt-001", "A-12");
        when(orders.findById(order.getId())).thenReturn(Optional.of(order));

        Order found = service.find(order.getId());

        assertThat(found).isSameAs(order);
    }

    @Test
    void throwsForAnUnknownOrder() {
        UUID orderId = UUID.randomUUID();
        when(orders.findById(orderId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.find(orderId))
            .isInstanceOf(UnknownOrderException.class)
            .hasMessage("Unknown order " + orderId);
    }

    @Test
    void rejectsAMissingId() {
        assertThatThrownBy(() -> service.find(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessage("orderId");
    }
}
