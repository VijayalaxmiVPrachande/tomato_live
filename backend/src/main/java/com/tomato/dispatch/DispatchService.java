package com.tomato.dispatch;

import com.tomato.common.ApiException;
import com.tomato.dispatch.DispatchMessages.DispatchOrder;
import com.tomato.riders.RiderLocationService;
import com.tomato.tracking.TrackingEvents;
import com.tomato.riders.RiderLocationService.NearbyRider;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DispatchService {
    private final JdbcTemplate jdbc;
    private final RiderLocationService locations;
    private final DispatchOutbox outbox;
    private final DispatchWakeup wakeup;
    private final ApplicationEventPublisher events;
    private final List<Double> radii;
    private final long offerSeconds;
    private final long cooldownSeconds;
    private final long maxRetryMinutes;
    private final boolean surgeEnabled;
    private final double surgeThreshold;
    private final boolean batchingEnabled;

    public DispatchService(JdbcTemplate jdbc, RiderLocationService locations, DispatchOutbox outbox, DispatchWakeup wakeup, ApplicationEventPublisher events,
                           @Value("${app.dispatch.radius-km:3,5,8}") String radiusText,
                           @Value("${app.dispatch.offer-timeout-seconds:30}") long offerSeconds,
                           @Value("${app.dispatch.offered-cooldown-seconds:120}") long cooldownSeconds,
                           @Value("${app.dispatch.max-retry-minutes:15}") long maxRetryMinutes,
                           @Value("${app.dispatch.surge-enabled:true}") boolean surgeEnabled,
                           @Value("${app.dispatch.surge-threshold:1.0}") double surgeThreshold,
                           @Value("${app.dispatch.batching-enabled:true}") boolean batchingEnabled) {
        this.jdbc = jdbc; this.locations = locations; this.outbox = outbox;
        this.wakeup = wakeup;
        this.events = events;
        this.radii = java.util.Arrays.stream(radiusText.split(",")).map(String::trim).map(Double::parseDouble).toList();
        if (radii.isEmpty() || radii.stream().anyMatch(value -> value <= 0))
            throw new IllegalArgumentException("Dispatch radii must be positive");
        this.offerSeconds = offerSeconds;
        this.cooldownSeconds = cooldownSeconds;
        this.maxRetryMinutes = maxRetryMinutes;
        this.surgeEnabled = surgeEnabled;
        this.surgeThreshold = surgeThreshold;
        this.batchingEnabled = batchingEnabled;
    }

    @RabbitListener(queues = DispatchRabbitConfig.READY)
    @Transactional
    public void onDispatch(DispatchOrder message) { process(message.orderId(), message.attempt(), message.wake()); }

    @Transactional
    public void process(UUID orderId, int attempt) {
        process(orderId, attempt, false);
    }

    @Transactional
    public void process(UUID orderId, int attempt, boolean wake) {
        if (surgeEnabled) jdbc.execute("SELECT pg_advisory_xact_lock(744219, 1)");
        List<Order> rows = jdbc.query("SELECT o.id,o.restaurant_id,o.status,o.assigned_rider_id,o.dispatch_attempt, " +
                        "o.updated_at, " +
                        "ST_Y(r.location::geometry) AS lat,ST_X(r.location::geometry) AS lng " +
                        "FROM orders o JOIN restaurants r ON r.id=o.restaurant_id WHERE o.id=? FOR UPDATE OF o",
                (rs, n) -> new Order(rs.getObject("id", UUID.class), rs.getObject("restaurant_id", UUID.class), rs.getString("status"),
                        rs.getObject("assigned_rider_id", UUID.class), rs.getInt("dispatch_attempt"),
                        rs.getTimestamp("updated_at").toInstant(), rs.getDouble("lat"), rs.getDouble("lng")), orderId);
        if (rows.isEmpty()) return;
        Order order = rows.getFirst();
        if (!order.status().equals("READY") || order.assignedRiderId() != null || attempt != order.attempt()) {
            if (wake) wakeup.resumed(orderId, attempt);
            return;
        }
        if (java.time.Duration.between(order.updatedAt(), Instant.now()).toMinutes() >= maxRetryMinutes && !wake) {
            wakeup.stopped(orderId, attempt);
            return;
        }
        if (wake) wakeup.resumed(orderId, attempt);
        Integer active = jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=? AND status IN ('PENDING','ACCEPTED')",
                Integer.class, orderId);
        if (active != null && active > 0) return;

        DispatchMetrics metrics = dispatchMetrics();
        boolean surge = surgeEnabled && metrics.surgeLevel() > surgeThreshold;

        List<Candidate> candidates = new ArrayList<>();
        long effectiveCooldown = surge ? Math.max(0, cooldownSeconds / 2) : cooldownSeconds;
        if (surge) {
            double widestRadius = radii.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
            candidates = eligible(orderId, locations.nearby(order.lat(), order.lng(), widestRadius), effectiveCooldown);
        } else {
            int radiusIndex = Math.min(attempt, radii.size() - 1);
            for (int i = 0; i <= radiusIndex; i++) {
                List<NearbyRider> inRadius = locations.nearby(order.lat(), order.lng(), radii.get(i));
                candidates = eligible(orderId, inRadius, effectiveCooldown);
                if (!candidates.isEmpty()) break;
            }
        }
        if (surge && !candidates.isEmpty() && !oldestDispatchableOrder().map(order.id()::equals).orElse(true)) {
            int nextAttempt = attempt + 1;
            jdbc.update("UPDATE orders SET dispatch_attempt=? WHERE id=?", nextAttempt, orderId);
            outbox.dispatch(orderId, nextAttempt);
            return;
        }
        Set<UUID> batchRiders = batchingEnabled && !candidates.isEmpty() ? batchableRiders(order, candidates) : Set.of();
        candidates.sort(Comparator.comparing((Candidate candidate) -> !batchRiders.contains(candidate.rider().id()))
                .thenComparingDouble(candidate -> candidate.rider().distanceKm())
                .thenComparingInt(Candidate::load).thenComparing(candidate -> candidate.rider().id()));
        for (Candidate candidate : candidates) {
            int reserved = jdbc.update("UPDATE riders SET active_load=active_load+1 WHERE id=? AND active_load<capacity",
                    candidate.rider().id());
            if (reserved != 1) continue;
            UUID offerId = UUID.randomUUID();
            jdbc.update("INSERT INTO offers (id,order_id,rider_id,status,expires_at) VALUES (?,?,?,'PENDING',?)",
                    offerId, orderId, candidate.rider().id(), Timestamp.from(Instant.now().plusSeconds(offerSeconds)));
            outbox.timeout(orderId, offerId);
            return;
        }

        int nextAttempt = attempt + 1;
        jdbc.update("UPDATE orders SET dispatch_attempt=? WHERE id=?", nextAttempt, orderId);
        outbox.dispatch(orderId, nextAttempt);
    }

    @Transactional
    public boolean expire(UUID orderId, UUID offerId) {
        List<String> orderStates = jdbc.query("SELECT status FROM orders WHERE id=? FOR UPDATE",
                (rs, n) -> rs.getString("status"), orderId);
        if (orderStates.isEmpty()) return false;
        List<UUID> riderIds = jdbc.query("SELECT rider_id FROM offers WHERE id=? AND order_id=? " +
                        "AND status='PENDING' AND expires_at<=now()",
                (rs, n) -> rs.getObject("rider_id", UUID.class), offerId, orderId);
        if (riderIds.isEmpty()) return false;
        UUID riderId = riderIds.getFirst();
        int expired = jdbc.update("UPDATE offers SET status='EXPIRED',updated_at=now() WHERE id=? " +
                "AND status='PENDING' AND expires_at<=now()", offerId);
        if (expired != 1) return false;
        release(riderId);
        Integer attempt = jdbc.queryForObject("SELECT dispatch_attempt FROM orders WHERE id=? FOR UPDATE", Integer.class, orderId);
        String status = jdbc.queryForObject("SELECT status FROM orders WHERE id=?", String.class, orderId);
        UUID assigned = jdbc.queryForObject("SELECT assigned_rider_id FROM orders WHERE id=?", UUID.class, orderId);
        if ("READY".equals(status) && assigned == null) outbox.dispatch(orderId, attempt == null ? 0 : attempt);
        return true;
    }

    @Transactional
    public AcceptResult accept(UUID riderId, UUID offerId) {
        Offer offer = jdbc.query("SELECT order_id,rider_id FROM offers WHERE id=?", (rs, n) ->
                new Offer(rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class)), offerId)
                .stream().findFirst().orElseThrow(() -> new ApiException(404, "Offer was not found"));
        List<Order> rows = jdbc.query("SELECT id,restaurant_id,status,assigned_rider_id,dispatch_attempt,0.0 AS lat,0.0 AS lng " +
                "FROM orders WHERE id=? FOR UPDATE", (rs, n) -> new Order(rs.getObject("id", UUID.class),
                rs.getObject("restaurant_id", UUID.class), rs.getString("status"), rs.getObject("assigned_rider_id", UUID.class), rs.getInt("dispatch_attempt"),
                rs.getDouble("lat"), rs.getDouble("lng")), offer.orderId());
        if (rows.isEmpty()) throw new ApiException(404, "Order was not found");
        Order order = rows.getFirst();
        if (!offer.riderId().equals(riderId)) throw new ApiException(403, "Offer belongs to another rider");
        if (!order.status().equals("READY") || order.assignedRiderId() != null)
            throw new ApiException(409, "Order is no longer available for this offer");
        jdbc.query("SELECT id FROM riders WHERE id=? FOR UPDATE", (rs, n) -> rs.getObject("id", UUID.class), riderId);
        List<UUID> accepted = jdbc.query("UPDATE offers SET status='ACCEPTED',updated_at=now() WHERE id=? " +
                        "AND rider_id=? AND status='PENDING' AND expires_at>now() RETURNING rider_id",
                (rs, n) -> rs.getObject("rider_id", UUID.class), offerId, riderId);
        if (accepted.isEmpty()) {
            expireLateOffer(offerId, offer.orderId(), riderId);
            return new AcceptResult(null, "Offer is no longer pending or has expired");
        }
        UUID batchId = batchingEnabled ? batchParent(riderId, order.restaurantId(), offer.orderId()) : null;
        jdbc.update("UPDATE orders SET assigned_rider_id=?,batch_id=?,updated_at=now() WHERE id=? AND status='READY' " +
                "AND assigned_rider_id IS NULL", riderId, batchId, offer.orderId());
        events.publishEvent(new TrackingEvents.RiderAssigned(offer.orderId()));
        return new AcceptResult(new AcceptResponse(offerId, offer.orderId(), "ACCEPTED"), null);
    }

    @Transactional
    public AcceptResult reject(UUID riderId, UUID offerId) {
        Offer offer=jdbc.query("SELECT order_id,rider_id FROM offers WHERE id=?",(rs,n)->
                new Offer(rs.getObject("order_id",UUID.class),rs.getObject("rider_id",UUID.class)),offerId)
                .stream().findFirst().orElseThrow(()->new ApiException(404,"Offer was not found"));
        List<Order> rows=jdbc.query("SELECT id,restaurant_id,status,assigned_rider_id,dispatch_attempt,0.0 AS lat,0.0 AS lng FROM orders WHERE id=? FOR UPDATE",
                (rs,n)->new Order(rs.getObject("id",UUID.class),rs.getObject("restaurant_id",UUID.class),rs.getString("status"),rs.getObject("assigned_rider_id",UUID.class),rs.getInt("dispatch_attempt"),rs.getDouble("lat"),rs.getDouble("lng")),offer.orderId());
        if(rows.isEmpty()) throw new ApiException(404,"Order was not found");
        Order order=rows.getFirst();
        if(!offer.riderId().equals(riderId)) throw new ApiException(403,"Offer belongs to another rider");
        if(!order.status().equals("READY")||order.assignedRiderId()!=null) throw new ApiException(409,"Order is no longer available for this offer");
        List<UUID> rejected=jdbc.query("UPDATE offers SET status='REJECTED',updated_at=now() WHERE id=? AND rider_id=? AND status='PENDING' AND expires_at>now() RETURNING rider_id",
                (rs,n)->rs.getObject("rider_id",UUID.class),offerId,riderId);
        if(rejected.isEmpty()) {
            expireLateOffer(offerId,offer.orderId(),riderId);
            return new AcceptResult(null,"Offer is no longer pending or has expired");
        }
        release(riderId);
        outbox.dispatch(offer.orderId(),order.attempt());
        return new AcceptResult(new AcceptResponse(offerId,offer.orderId(),"REJECTED"),null);
    }

    private void expireLateOffer(UUID offerId, UUID orderId, UUID riderId) {
        int expired = jdbc.update("UPDATE offers SET status='EXPIRED',updated_at=now() WHERE id=? AND rider_id=? " +
                "AND status='PENDING' AND expires_at<=now()", offerId, riderId);
        if (expired == 1) {
            release(riderId);
            List<ReadyOrder> ready = jdbc.query("SELECT dispatch_attempt FROM orders WHERE id=? " +
                            "AND status='READY' AND assigned_rider_id IS NULL",
                    (rs, n) -> new ReadyOrder(rs.getInt("dispatch_attempt")), orderId);
            if (!ready.isEmpty()) outbox.dispatch(orderId, ready.getFirst().attempt());
        }
    }

    private List<Candidate> eligible(UUID orderId, List<NearbyRider> nearby, long reofferCooldownSeconds) {
        if (nearby.isEmpty()) return new ArrayList<>();
        java.util.Map<UUID, NearbyRider> byId = new java.util.HashMap<>(nearby.size());
        nearby.forEach(rider -> byId.put(rider.id(), rider));
        String placeholders = String.join(",", java.util.Collections.nCopies(nearby.size(), "?"));
        List<Object> args = new ArrayList<>(nearby.size() + 2);
        nearby.forEach(rider -> args.add(rider.id()));
        args.add(orderId);
        args.add(reofferCooldownSeconds);
        String sql = "SELECT r.id,r.active_load FROM riders r WHERE r.id IN (" + placeholders + ") " +
                "AND r.active_load<r.capacity AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.order_id=? " +
                "AND o.rider_id=r.id AND o.created_at>now()-(? * interval '1 second'))";
        return jdbc.query(sql, (rs, row) -> new Candidate(byId.get(rs.getObject("id", UUID.class)),
                rs.getInt("active_load")), args.toArray());
    }

    private Set<UUID> batchableRiders(Order order, List<Candidate> candidates) {
        String placeholders = String.join(",", java.util.Collections.nCopies(candidates.size(), "?"));
        List<Object> args = new ArrayList<>(candidates.size() + 2);
        args.add(order.restaurantId());
        candidates.forEach(candidate -> args.add(candidate.rider().id()));
        args.add(order.id());
        return new HashSet<>(jdbc.query("SELECT DISTINCT assigned_rider_id FROM orders WHERE restaurant_id=? " +
                        "AND status='READY' AND assigned_rider_id IN (" + placeholders + ") AND id<>?",
                (rs, row) -> rs.getObject("assigned_rider_id", UUID.class), args.toArray()));
    }

    private UUID batchParent(UUID riderId, UUID restaurantId, UUID orderId) {
        List<UUID> parents = jdbc.query("SELECT COALESCE(batch_id,id) FROM orders WHERE restaurant_id=? " +
                        "AND assigned_rider_id=? AND status='READY' AND id<>? ORDER BY created_at,id LIMIT 1",
                (rs, row) -> rs.getObject(1, UUID.class), restaurantId, riderId, orderId);
        return parents.isEmpty() ? null : parents.getFirst();
    }

    private java.util.Optional<UUID> oldestDispatchableOrder() {
        List<Order> waiting = jdbc.query("SELECT o.id,o.restaurant_id,o.status,o.assigned_rider_id,o.dispatch_attempt, " +
                        "o.updated_at,ST_Y(r.location::geometry) AS lat,ST_X(r.location::geometry) AS lng " +
                        "FROM orders o JOIN restaurants r ON r.id=o.restaurant_id WHERE o.status='READY' " +
                        "AND o.assigned_rider_id IS NULL AND o.updated_at>now()-(? * interval '1 minute') " +
                        "AND NOT EXISTS (SELECT 1 FROM offers f WHERE f.order_id=o.id AND f.status IN ('PENDING','ACCEPTED')) " +
                        "ORDER BY o.created_at,o.id",
                (rs, row) -> new Order(rs.getObject("id", UUID.class), rs.getObject("restaurant_id", UUID.class),
                        rs.getString("status"), rs.getObject("assigned_rider_id", UUID.class), rs.getInt("dispatch_attempt"),
                        rs.getTimestamp("updated_at").toInstant(), rs.getDouble("lat"), rs.getDouble("lng")), maxRetryMinutes);
        double widestRadius = radii.stream().mapToDouble(Double::doubleValue).max().orElseThrow();
        for (Order candidateOrder : waiting) {
            List<Candidate> possibleRiders = eligible(candidateOrder.id(),
                    locations.nearby(candidateOrder.lat(), candidateOrder.lng(), widestRadius), cooldownSeconds / 2);
            if (!possibleRiders.isEmpty()) return java.util.Optional.of(candidateOrder.id());
        }
        return java.util.Optional.empty();
    }

    public DispatchMetrics dispatchMetrics() {
        int readyWaiting = jdbc.queryForObject("SELECT count(*) FROM orders WHERE status='READY' AND assigned_rider_id IS NULL",
                Integer.class);
        Set<UUID> onlineIds = locations.onlineRiderIds();
        int freeCapacityRiders = 0;
        if (!onlineIds.isEmpty()) {
            String placeholders = String.join(",", java.util.Collections.nCopies(onlineIds.size(), "?"));
            freeCapacityRiders = jdbc.queryForObject("SELECT count(*) FROM riders WHERE id IN (" + placeholders + ") " +
                    "AND active_load<capacity", Integer.class, onlineIds.toArray());
        }
        double surgeLevel = freeCapacityRiders == 0
                ? (readyWaiting == 0 ? 0.0 : Double.MAX_VALUE)
                : readyWaiting / (double) freeCapacityRiders;
        return new DispatchMetrics(readyWaiting, onlineIds.size(), freeCapacityRiders, surgeLevel);
    }

    public boolean surgeEnabled() { return surgeEnabled; }
    public boolean batchingEnabled() { return batchingEnabled; }

    public record DispatchMetrics(int readyWaiting, int ridersOnline, int ridersWithFreeCapacity, double surgeLevel) {}

    private void release(UUID riderId) {
        int changed = jdbc.update("UPDATE riders SET active_load=active_load-1 WHERE id=? AND active_load>0", riderId);
        if (changed != 1) throw new IllegalStateException("Offer slot was already released");
        wakeup.wakeStoppedOrders();
    }

    private record Order(UUID id, UUID restaurantId, String status, UUID assignedRiderId, int attempt,
                         Instant updatedAt, double lat, double lng) {
        private Order(UUID id, UUID restaurantId, String status, UUID assignedRiderId, int attempt, double lat, double lng) {
            this(id, restaurantId, status, assignedRiderId, attempt, Instant.EPOCH, lat, lng);
        }
    }
    private record Offer(UUID orderId, UUID riderId) {}
    private record ReadyOrder(int attempt) {}
    private record Candidate(NearbyRider rider, int load) {}
    public record AcceptResponse(UUID offer_id, UUID order_id, String status) {}
    public record AcceptResult(AcceptResponse response, String error) {}
}
