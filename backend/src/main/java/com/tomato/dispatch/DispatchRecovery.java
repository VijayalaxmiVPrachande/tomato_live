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
    private final DispatchWakeup wakeup;
    public DispatchRecovery(JdbcTemplate jdbc, DispatchService dispatch, DispatchOutbox outbox, DispatchWakeup wakeup) {
        this.jdbc = jdbc; this.dispatch = dispatch; this.outbox = outbox; this.wakeup = wakeup;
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
        List<Ready> stopped = jdbc.query("SELECT o.id,o.dispatch_attempt FROM orders o WHERE o.status='READY' " +
                        "AND o.assigned_rider_id IS NULL AND o.updated_at<=now()-interval '15 minutes' " +
                        "AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id " +
                        "AND f.status IN ('PENDING','ACCEPTED'))",
                (rs, n) -> new Ready(rs.getObject("id", UUID.class), rs.getInt("dispatch_attempt")));
        stopped.forEach(order -> wakeup.stopped(order.id(), order.attempt()));
        List<Ready> ready = jdbc.query("SELECT o.id,o.dispatch_attempt FROM orders o WHERE o.status='READY' " +
                        "AND o.assigned_rider_id IS NULL AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id " +
                        "AND f.status IN ('PENDING','ACCEPTED')) AND NOT EXISTS (SELECT 1 FROM dispatch_outbox d " +
                        "WHERE d.order_id=o.id AND d.event_type='DISPATCH_ORDER' AND d.published_at IS NULL) " +
                        "AND o.updated_at > now() - interval '15 minutes'",
                (rs, n) -> new Ready(rs.getObject("id", UUID.class), rs.getInt("dispatch_attempt")));
        ready.forEach(order -> outbox.dispatch(order.id(), order.attempt()));
    }

    private record Ready(UUID id, int attempt) {}
    private record Timeout(UUID orderId, UUID offerId) {}
}
