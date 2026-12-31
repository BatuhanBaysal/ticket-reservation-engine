package com.ticket.system;

import com.ticket.system.Probe.Result;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class GatewayCalls {

    static final String EVENT_ID = "evt-system";

    private static final Pattern ORDER_ID = Pattern.compile("\"orderId\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");

    private final SystemStack stack;
    private final Probe probe = new Probe();

    GatewayCalls(SystemStack stack) {
        this.stack = stack;
    }

    Result createOrder(String customer, String key, String seat, Map<String, String> extra) {
        Map<String, String> headers = new HashMap<>(extra);
        headers.put("Idempotency-Key", key);
        headers.put("X-Customer-Id", customer);
        String body = "{\"eventId\":\"" + EVENT_ID + "\",\"seatId\":\"" + seat + "\"}";
        return probe.post(stack.url(Service.GATEWAY) + "/api/orders", headers, body);
    }

    Result createOrder(String customer) {
        String seat = SystemData.insertSeat(stack, EVENT_ID);
        return createOrder(customer, "key-" + UUID.randomUUID(), seat, Map.of());
    }

    Result get(String path, Map<String, String> headers) {
        return probe.get(stack.url(Service.GATEWAY) + path, headers);
    }

    static UUID orderIdOf(Result result) {
        Matcher matcher = ORDER_ID.matcher(result.body());
        if (!matcher.find()) {
            throw new IllegalStateException("No order id in: " + result.body());
        }
        return UUID.fromString(matcher.group(1));
    }

    long ordersOf(String customer) {
        return stack.count(Service.ORDER, "SELECT count(*) FROM orders WHERE customer_id = ?", customer);
    }

    long ordersWithKey(String key) {
        return stack.count(Service.ORDER, "SELECT count(*) FROM orders WHERE idempotency_key = ?", key);
    }

    long messages(Service service, String correlationId) {
        return stack.count(service,
            "SELECT count(*) FROM outbox_event WHERE payload->>'correlationId' = ?", correlationId);
    }
}
