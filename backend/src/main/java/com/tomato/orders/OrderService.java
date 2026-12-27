package com.tomato.orders;

import com.tomato.common.ApiException;
import com.tomato.dispatch.DispatchOutbox;
import com.tomato.orders.OrderController.CreateOrderRequest;
import com.tomato.orders.OrderController.ItemRequest;
import com.tomato.orders.OrderController.ItemResponse;
import com.tomato.orders.OrderController.LocationResponse;
import com.tomato.orders.OrderController.OrderResponse;
import com.tomato.tracking.TrackingEvents;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.tomato.dispatch.DispatchWakeup;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {
    private final JdbcTemplate jdbc;
    private final DispatchOutbox outbox;
    private final ApplicationEventPublisher events;
    private final DispatchWakeup dispatchWakeup;

    public OrderService(JdbcTemplate jdbc, DispatchOutbox outbox, ApplicationEventPublisher events, DispatchWakeup dispatchWakeup) {
        this.jdbc = jdbc; this.outbox = outbox; this.events = events; this.dispatchWakeup = dispatchWakeup;
    }

    public record CreateResult(OrderResponse order, boolean created) {}
    private record LockedOrder(UUID id, UUID customerId, UUID restaurantId, UUID assignedRiderId,
                               OrderStatus status, long total, Instant paidAt) {}

    @Transactional
    public CreateResult create(UUID customerId, String idempotencyKey, CreateOrderRequest request) {
        if (customerId == null) throw new ApiException(401, "Authentication is required");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128)
            throw new ApiException(400, "Idempotency-Key is required and must be at most 128 characters");
        if (!exists("SELECT EXISTS (SELECT 1 FROM restaurants WHERE id = ?)", request.restaurant_id()))
            throw new ApiException(404, "Restaurant was not found");

        if (request.delivery_location() == null) {
            LocationResponse restaurantLocation = jdbc.queryForObject(
                    "SELECT ST_Y(location::geometry), ST_X(location::geometry) FROM restaurants WHERE id = ?",
                    (rs, row) -> new LocationResponse(rs.getDouble(1), rs.getDouble(2)), request.restaurant_id());
            request = new CreateOrderRequest(request.restaurant_id(), request.items(),
                    new OrderController.LocationRequest(restaurantLocation.lat(), restaurantLocation.lng()), request.total());
        }

        long total = request.total() == null ? calculateTotal(request.items()) : request.total();
        String requestHash = requestHash(request);
        UUID id = UUID.randomUUID();
        String insert = """
                INSERT INTO orders (id, customer_id, restaurant_id, status, total, idempotency_key, request_hash,
                                    delivery_location, created_at, updated_at)
                VALUES (?, ?, ?, 'PLACED', ?, ?, ?, ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography, now(), now())
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                RETURNING id
                """;
        List<UUID> inserted = jdbc.query(insert, (rs, row) -> rs.getObject("id", UUID.class), id, customerId,
                request.restaurant_id(), total, idempotencyKey, requestHash,
                request.delivery_location().lng(), request.delivery_location().lat());
        if (inserted.isEmpty()) {
            var existing = jdbc.query("SELECT id, request_hash FROM orders WHERE customer_id = ? AND idempotency_key = ?",
                    (rs, row) -> new Object[]{rs.getObject("id", UUID.class), rs.getString("request_hash").trim()},
                    customerId, idempotencyKey);
            if (existing.isEmpty()) throw new ApiException(409, "Idempotent order request conflicted; retry the request");
            Object[] stored = existing.getFirst();
            if (!MessageDigest.isEqual(requestHash.getBytes(StandardCharsets.US_ASCII),
                    ((String) stored[1]).getBytes(StandardCharsets.US_ASCII)))
                throw new ApiException(409, "Idempotency-Key was already used with a different request");
            return new CreateResult(loadOrder((UUID) stored[0]), false);
        }

        try {
            List<Object[]> itemBatch = new ArrayList<>(request.items().size());
            for (int i = 0; i < request.items().size(); i++) {
                ItemRequest item = request.items().get(i);
                itemBatch.add(new Object[]{UUID.randomUUID(), id, i, item.name().trim(), item.qty(), item.price()});
            }
            jdbc.batchUpdate("INSERT INTO order_items (id, order_id, item_number, name, qty, price) VALUES (?, ?, ?, ?, ?, ?)", itemBatch);
            jdbc.update("INSERT INTO order_status_history (order_id, previous_status, new_status, actor_id, actor_role) " +
                            "VALUES (?, NULL, 'PLACED', ?, 'CUSTOMER')", id, customerId);
        } catch (DataIntegrityViolationException ex) {
            throw new ApiException(400, "Order request violates a data constraint");
        }
        return new CreateResult(loadOrder(id), true);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(UUID orderId, UUID actorId, String role) {
        LockedOrder order = findOrder(orderId, false);
        authorizeRead(order, actorId, role);
        return loadOrder(orderId);
    }

    @Transactional
    public OrderResponse changeStatus(UUID orderId, UUID actorId, String role, OrderStatus next) {
        LockedOrder order = findOrder(orderId, true);
        if (order.status() == next || order.status() == OrderStatus.CANCELLED ||
                order.status() == OrderStatus.DELIVERED)
            throw new ApiException(409, "Order status cannot be changed from " + order.status());
        checkTransitionActor(order, actorId, role, next);

        if (next == OrderStatus.ACCEPTED && order.paidAt() == null)
            throw new ApiException(409, "Order cannot be accepted before payment succeeds");
        if (next == OrderStatus.ACCEPTED && order.status() != OrderStatus.PLACED)
            throw new ApiException(409, "Order can only be accepted from PLACED");
        if (next == OrderStatus.READY && order.status() != OrderStatus.ACCEPTED)
            throw new ApiException(409, "Order can only become READY from ACCEPTED");
        if (next == OrderStatus.PICKED_UP && order.status() != OrderStatus.READY)
            throw new ApiException(409, "Order can only be picked up from READY");
        if (next == OrderStatus.DELIVERED && order.status() != OrderStatus.PICKED_UP)
            throw new ApiException(409, "Order can only be delivered from PICKED_UP");

        if (next == OrderStatus.CANCELLED && role.equals("ADMIN") &&
                (order.status() == OrderStatus.PICKED_UP || order.status() == OrderStatus.DELIVERED))
            throw new ApiException(409, "Admin cannot cancel an order after pickup");
        if (next == OrderStatus.CANCELLED && role.equals("CUSTOMER") && order.status() != OrderStatus.PLACED)
            throw new ApiException(409, "Customer can cancel only while the order is PLACED");
        if (next == OrderStatus.CANCELLED && role.equals("RESTAURANT") &&
                order.status() != OrderStatus.PLACED && order.status() != OrderStatus.ACCEPTED)
            throw new ApiException(409, "Restaurant can cancel only while the order is PLACED or ACCEPTED");

        jdbc.update("UPDATE orders SET status = ?, updated_at = now() WHERE id = ?", next.name(), orderId);
        jdbc.update("INSERT INTO order_status_history (order_id, previous_status, new_status, actor_id, actor_role) " +
                        "VALUES (?, ?, ?, ?, ?)", orderId, order.status().name(), next.name(), actorId, role);

        if (next == OrderStatus.READY) outbox.dispatch(orderId, 0);
        if (next == OrderStatus.CANCELLED) finishActiveOffer(orderId, "CANCELLED");
        if (next == OrderStatus.DELIVERED) finishActiveOffer(orderId, "COMPLETED");
        events.publishEvent(new TrackingEvents.StatusChanged(orderId));
        return loadOrder(orderId);
    }

    private void checkTransitionActor(LockedOrder order, UUID actorId, String role, OrderStatus next) {
        if (role.equals("ADMIN")) {
            if (next != OrderStatus.CANCELLED) throw new ApiException(409, "Admin may only cancel an order");
            return;
        }
        if (role.equals("CUSTOMER")) {
            if (!order.customerId().equals(actorId)) throw new ApiException(403, "Order belongs to another customer");
            if (next != OrderStatus.CANCELLED) throw new ApiException(409, "Customer may only cancel an order");
            return;
        }
        if (role.equals("RESTAURANT")) {
            if (!order.restaurantId().equals(actorId)) throw new ApiException(403, "Order belongs to another restaurant");
            if (next != OrderStatus.ACCEPTED && next != OrderStatus.READY && next != OrderStatus.CANCELLED)
                throw new ApiException(409, "Restaurant cannot set this order status");
            return;
        }
        if (role.equals("RIDER")) {
            if (order.assignedRiderId() == null || !order.assignedRiderId().equals(actorId))
                throw new ApiException(403, "Order is not assigned to this rider");
            if (next != OrderStatus.PICKED_UP && next != OrderStatus.DELIVERED)
                throw new ApiException(409, "Rider cannot set this order status");
            return;
        }
        throw new ApiException(403, "Actor cannot change order status");
    }

    private void authorizeRead(LockedOrder order, UUID actorId, String role) {
        if (role.equals("ADMIN") || order.customerId().equals(actorId) || order.restaurantId().equals(actorId) ||
                (order.assignedRiderId() != null && order.assignedRiderId().equals(actorId))) return;
        throw new ApiException(403, "Order belongs to another actor");
    }

    private LockedOrder findOrder(UUID orderId, boolean lock) {
        String sql = "SELECT id, customer_id, restaurant_id, assigned_rider_id, status, total, paid_at " +
                "FROM orders WHERE id = ?" + (lock ? " FOR UPDATE" : "");
        List<LockedOrder> rows = jdbc.query(sql, (rs, row) -> new LockedOrder(
                rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getObject("restaurant_id", UUID.class), rs.getObject("assigned_rider_id", UUID.class),
                OrderStatus.valueOf(rs.getString("status")), rs.getLong("total"), instant(rs.getTimestamp("paid_at"))), orderId);
        if (rows.isEmpty()) throw new ApiException(404, "Order was not found");
        return rows.getFirst();
    }

    private OrderResponse loadOrder(UUID orderId) {
        return jdbc.query("""
                SELECT o.id, o.status, o.total, o.customer_id, o.restaurant_id, o.assigned_rider_id, o.paid_at, o.batch_id,
                       ST_Y(o.delivery_location::geometry) AS lat, ST_X(o.delivery_location::geometry) AS lng,
                       i.name AS item_name, i.qty AS item_qty, i.price AS item_price
                FROM orders o LEFT JOIN order_items i ON i.order_id = o.id
                WHERE o.id = ? ORDER BY i.item_number
                """, rs -> {
            if (!rs.next()) throw new ApiException(404, "Order was not found");
            UUID id = rs.getObject("id", UUID.class);
            OrderStatus status = OrderStatus.valueOf(rs.getString("status"));
            long total = rs.getLong("total");
            UUID customerId = rs.getObject("customer_id", UUID.class);
            UUID restaurantId = rs.getObject("restaurant_id", UUID.class);
            UUID riderId = rs.getObject("assigned_rider_id", UUID.class);
            Instant paidAt = instant(rs.getTimestamp("paid_at"));
            UUID batchId = rs.getObject("batch_id", UUID.class);
            LocationResponse location = new LocationResponse(rs.getDouble("lat"), rs.getDouble("lng"));
            List<ItemResponse> items = new ArrayList<>();
            do {
                if (rs.getString("item_name") != null)
                    items.add(new ItemResponse(rs.getString("item_name"), rs.getInt("item_qty"), rs.getLong("item_price")));
            } while (rs.next());
            return new OrderResponse(id, status, total, customerId, restaurantId, riderId, paidAt, location, items, batchId);
        }, orderId);
    }

    private void finishActiveOffer(UUID orderId, String finalStatus) {
        List<UUID> riderIds = jdbc.query("UPDATE offers SET status = ?, updated_at = now() " +
                        "WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') RETURNING rider_id",
                (rs, row) -> rs.getObject("rider_id", UUID.class), finalStatus, orderId);
        for (UUID riderId : riderIds) {
            int released = jdbc.update("UPDATE riders SET active_load = active_load - 1 " +
                    "WHERE id = ? AND active_load > 0", riderId);
            if (released != 1) throw new IllegalStateException("Active offer had no reserved rider load");
        }
        if (!riderIds.isEmpty()) dispatchWakeup.wakeStoppedOrders();
    }

    private long calculateTotal(List<ItemRequest> items) {
        try {
            long total = 0;
            for (ItemRequest item : items) total = Math.addExact(total, Math.multiplyExact(item.price(), item.qty()));
            return total;
        } catch (ArithmeticException ex) {
            throw new ApiException(400, "Order total is too large");
        }
    }

    private String requestHash(CreateOrderRequest request) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream data = new DataOutputStream(bytes)) {
                data.writeUTF(request.restaurant_id().toString());
                data.writeLong(request.total() == null ? calculateTotal(request.items()) : request.total());
                data.writeInt(request.items().size());
                for (ItemRequest item : request.items()) {
                    data.writeUTF(item.name().trim());
                    data.writeInt(item.qty());
                    data.writeLong(item.price());
                }
                data.writeLong(Double.doubleToLongBits(request.delivery_location().lat()));
                data.writeLong(Double.doubleToLongBits(request.delivery_location().lng()));
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Could not hash order request", ex);
        }
    }

    private boolean exists(String sql, Object... args) {
        Boolean exists = jdbc.queryForObject(sql, Boolean.class, args);
        return Boolean.TRUE.equals(exists);
    }

    private static Instant instant(Timestamp timestamp) { return timestamp == null ? null : timestamp.toInstant(); }
}
