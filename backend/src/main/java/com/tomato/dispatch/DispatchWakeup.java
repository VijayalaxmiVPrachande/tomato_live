package com.tomato.dispatch;

import java.util.Set;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Wakes orders whose normal retry window ended, using Redis as the idle-safe index. */
@Service
public class DispatchWakeup {
    public static final String STOPPED_ORDERS = "dispatch:stopped-orders";
    private static final String WAKE_LOCK = "dispatch:stopped-wake-lock";
    private final StringRedisTemplate redis;
    private final DispatchOutbox outbox;
    private final JdbcTemplate jdbc;

    public DispatchWakeup(StringRedisTemplate redis, DispatchOutbox outbox, JdbcTemplate jdbc) {
        this.redis = redis;
        this.outbox = outbox;
        this.jdbc = jdbc;
    }

    public void stopped(UUID orderId, int attempt) {
        redis.opsForSet().add(STOPPED_ORDERS, orderId + ":" + attempt);
    }

    @Transactional
    public void wakeStoppedOrders() {
        Set<String> stopped;
        Boolean acquired;
        try {
            stopped = redis.opsForSet().members(STOPPED_ORDERS);
            if (stopped == null || stopped.isEmpty()) return;
            acquired = redis.opsForValue().setIfAbsent(WAKE_LOCK, "1", 10, TimeUnit.SECONDS);
        } catch (DataAccessException unavailable) {
            return;
        }
        if (stopped == null || stopped.isEmpty()) return;
        if (!Boolean.TRUE.equals(acquired)) return;
        List<StoppedOrder> parsed = new ArrayList<>(stopped.size());
        for (String entry : stopped) {
            String[] parts = entry.split(":", 2);
            try {
                if (parts.length != 2) throw new IllegalArgumentException("Malformed stopped-order marker");
                parsed.add(new StoppedOrder(UUID.fromString(parts[0]), Integer.parseInt(parts[1]), entry));
            } catch (IllegalArgumentException invalid) {
                redis.opsForSet().remove(STOPPED_ORDERS, entry);
            }
        }
        if (parsed.isEmpty()) return;

        String values = String.join(",", java.util.Collections.nCopies(parsed.size(), "(?,?)"));
        String sql = "SELECT o.id,o.dispatch_attempt FROM orders o " +
                "WHERE (o.id,o.dispatch_attempt) IN (VALUES " + values + ") " +
                "AND o.status='READY' AND o.assigned_rider_id IS NULL " +
                "AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id AND f.status IN ('PENDING','ACCEPTED'))";
        List<Object> args = new ArrayList<>(parsed.size() * 2);
        parsed.forEach(order -> { args.add(order.id()); args.add(order.attempt()); });
        Set<String> valid = new HashSet<>(jdbc.query(sql, (rs, row) -> rs.getObject("id", UUID.class) + ":" +
                rs.getInt("dispatch_attempt"), args.toArray()));
        for (StoppedOrder order : parsed) {
            if (!valid.contains(order.key())) {
                redis.opsForSet().remove(STOPPED_ORDERS, order.key());
                continue;
            }
            outbox.dispatch(order.id(), order.attempt(), true);
        }
    }

    public void resumed(UUID orderId, int attempt) {
        redis.opsForSet().remove(STOPPED_ORDERS, orderId + ":" + attempt);
    }

    private record StoppedOrder(UUID id, int attempt, String key) {}
}
