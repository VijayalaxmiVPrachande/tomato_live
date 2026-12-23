package com.tomato.dispatch;

import java.util.List;
import java.util.UUID;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class DispatchRecovery {
    private final JdbcTemplate jdbc;
    private final DispatchService dispatch;
    private final DispatchOutbox outbox;
    public DispatchRecovery(JdbcTemplate jdbc, DispatchService dispatch, DispatchOutbox outbox) {
        this.jdbc = jdbc; this.dispatch = dispatch; this.outbox = outbox;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void recoverDispatch() {
        List<Timeout> expired = jdbc.query("SELECT order_id,id FROM offers WHERE status='PENDING' AND expires_at<=now()",
                (rs, n) -> new Timeout(rs.getObject("order_id", UUID.class), rs.getObject("id", UUID.class)));
        expired.forEach(offer -> dispatch.expire(offer.orderId(), offer.offerId()));
        recoverReadyOrders();
    }

    @Transactional
    public void recoverReadyOrders() {
        List<Ready> ready = jdbc.query("SELECT o.id,o.dispatch_attempt FROM orders o WHERE o.status='READY' " +
                        "AND o.assigned_rider_id IS NULL AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id " +
                        "AND f.status IN ('PENDING','ACCEPTED')) AND NOT EXISTS (SELECT 1 FROM dispatch_outbox d " +
                        "WHERE d.order_id=o.id AND d.event_type='DISPATCH_ORDER' AND d.published_at IS NULL)",
                (rs, n) -> new Ready(rs.getObject("id", UUID.class), rs.getInt("dispatch_attempt")));
        ready.forEach(order -> outbox.dispatch(order.id(), order.attempt()));
    }

    private record Ready(UUID id, int attempt) {}
    private record Timeout(UUID orderId, UUID offerId) {}
}
