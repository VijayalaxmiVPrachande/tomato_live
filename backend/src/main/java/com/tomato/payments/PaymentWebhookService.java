package com.tomato.payments;

import com.tomato.common.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PaymentWebhookService {
    private final JdbcTemplate jdbc;

    public PaymentWebhookService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record AcceptedEvent(String event_id, UUID order_id, Instant paid_at) {}
    private record PaymentOrder(UUID id, String status, long total, Instant paidAt) {}

    @Transactional
    public AcceptedEvent accept(String eventId, String type, UUID orderId, long amount) {
        if (eventId == null || eventId.isBlank() || eventId.length() > 200 || orderId == null || amount < 0)
            throw new ApiException(400, "Payment event fields are invalid");
        if (!"payment.succeeded".equals(type)) throw new ApiException(400, "Unsupported payment event type");
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM payment_events WHERE event_id = ?)",
                Boolean.class, eventId))) throw new ApiException(409, "Payment event was already processed");

        List<PaymentOrder> orders = jdbc.query("SELECT id, status, total, paid_at FROM orders WHERE id = ? FOR UPDATE",
                (rs, row) -> new PaymentOrder(rs.getObject("id", UUID.class), rs.getString("status"),
                        rs.getLong("total"), timestampToInstant(rs.getTimestamp("paid_at"))), orderId);
        if (orders.isEmpty()) throw new ApiException(404, "Order was not found");
        PaymentOrder order = orders.getFirst();
        if (order.total() != amount) throw new ApiException(409, "Payment amount does not match order total");
        if ("CANCELLED".equals(order.status())) throw new ApiException(409, "Cancelled order cannot be paid");

        try {
            jdbc.update("INSERT INTO payment_events (event_id, event_type, order_id, amount) VALUES (?, ?, ?, ?)",
                    eventId, type, orderId, amount);
        } catch (DataIntegrityViolationException ex) {
            throw new ApiException(409, "Payment event was already processed");
        }
        jdbc.update("UPDATE orders SET paid_at = COALESCE(paid_at, now()), updated_at = now() WHERE id = ?", orderId);
        Instant paidAt = order.paidAt() == null ? jdbc.queryForObject(
                "SELECT paid_at FROM orders WHERE id = ?", Timestamp.class, orderId).toInstant() : order.paidAt();
        return new AcceptedEvent(eventId, orderId, paidAt);
    }

    private static Instant timestampToInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
