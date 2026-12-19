package com.ticket.system;

import java.util.UUID;

final class SystemData {

    private SystemData() {
    }

    static String insertSeat(SystemStack stack, String eventId) {
        String seat = "S-" + UUID.randomUUID().toString().substring(0, 8);
        stack.update(Service.INVENTORY, """
            INSERT INTO seat_inventory (id, event_id, seat_id, status, price, version)
            VALUES (gen_random_uuid(), ?, ?, 'AVAILABLE', 49.9, 0)
            """, eventId, seat);
        return seat;
    }
}
