package com.ticket.order.repository;

import com.ticket.order.domain.Order;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    Optional<Order> findByIdempotencyKey(String idempotencyKey);

    @Query(value = """
        SELECT id FROM orders
        WHERE status = 'AWAITING_PAYMENT'
          AND payment_completed_at IS NULL
          AND payment_attempts < :maxAttempts
          AND payment_deadline < :now
        ORDER BY payment_deadline
        LIMIT :limit
        """, nativeQuery = true)
    List<UUID> findIdsOverdueForPaymentRetry(
        @Param("now") Instant now, @Param("maxAttempts") int maxAttempts, @Param("limit") int limit);

    @Query(value = """
        SELECT id FROM orders
        WHERE status = 'AWAITING_PAYMENT'
          AND payment_completed_at IS NULL
          AND payment_attempts >= :maxAttempts
          AND payment_deadline < :now
        ORDER BY payment_deadline
        LIMIT :limit
        """, nativeQuery = true)
    List<UUID> findIdsOverdueAndExhausted(
        @Param("now") Instant now, @Param("maxAttempts") int maxAttempts, @Param("limit") int limit);
}
