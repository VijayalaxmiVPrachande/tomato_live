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
import java.util.List;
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

    public DispatchService(JdbcTemplate jdbc, RiderLocationService locations, DispatchOutbox outbox, DispatchWakeup wakeup, ApplicationEventPublisher events,
                           @Value("${app.dispatch.radius-km:3,5,8}") String radiusText,
                           @Value("${app.dispatch.offer-timeout-seconds:30}") long offerSeconds,
                           @Value("${app.dispatch.offered-cooldown-seconds:120}") long cooldownSeconds,
                           @Value("${app.dispatch.max-retry-minutes:15}") long maxRetryMinutes) {
        this.jdbc = jdbc; this.locations = locations; this.outbox = outbox;
        this.wakeup = wakeup;
        this.events = events;
        this.radii = java.util.Arrays.stream(radiusText.split(",")).map(String::trim).map(Double::parseDouble).toList();
        if (radii.isEmpty() || radii.stream().anyMatch(value -> value <= 0))
            throw new IllegalArgumentException("Dispatch radii must be positive");
        this.offerSeconds = offerSeconds;
        this.cooldownSeconds = cooldownSeconds;
        this.maxRetryMinutes = maxRetryMinutes;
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
        List<Order> rows = jdbc.query("SELECT o.id,o.status,o.assigned_rider_id,o.dispatch_attempt, " +
                        "o.updated_at, " +
                        "ST_Y(r.location::geometry) AS lat,ST_X(r.location::geometry) AS lng " +
                        "FROM orders o JOIN restaurants r ON r.id=o.restaurant_id WHERE o.id=? FOR UPDATE OF o",
                (rs, n) -> new Order(rs.getObject("id", UUID.class), rs.getString("status"),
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

        int radiusIndex = Math.min(attempt, radii.size() - 1);
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i <= radiusIndex; i++) {
            List<NearbyRider> inRadius = locations.nearby(order.lat(), order.lng(), radii.get(i));
            candidates = eligible(orderId, inRadius);
            if (!candidates.isEmpty()) break;
        }
        candidates.sort(Comparator.comparingDouble((Candidate candidate) -> candidate.rider().distanceKm())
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
        List<Order> rows = jdbc.query("SELECT id,status,assigned_rider_id,dispatch_attempt,0.0 AS lat,0.0 AS lng " +
                "FROM orders WHERE id=? FOR UPDATE", (rs, n) -> new Order(rs.getObject("id", UUID.class),
                rs.getString("status"), rs.getObject("assigned_rider_id", UUID.class), rs.getInt("dispatch_attempt"),
                rs.getDouble("lat"), rs.getDouble("lng")), offer.orderId());
        if (rows.isEmpty()) throw new ApiException(404, "Order was not found");
        Order order = rows.getFirst();
        if (!offer.riderId().equals(riderId)) throw new ApiException(403, "Offer belongs to another rider");
        if (!order.status().equals("READY") || order.assignedRiderId() != null)
            throw new ApiException(409, "Order is no longer available for this offer");
        List<UUID> accepted = jdbc.query("UPDATE offers SET status='ACCEPTED',updated_at=now() WHERE id=? " +
                        "AND rider_id=? AND status='PENDING' AND expires_at>now() RETURNING rider_id",
                (rs, n) -> rs.getObject("rider_id", UUID.class), offerId, riderId);
        if (accepted.isEmpty()) {
            expireLateOffer(offerId, offer.orderId(), riderId);
            return new AcceptResult(null, "Offer is no longer pending or has expired");
        }
        jdbc.update("UPDATE orders SET assigned_rider_id=?,updated_at=now() WHERE id=? AND status='READY' " +
                "AND assigned_rider_id IS NULL", riderId, offer.orderId());
        events.publishEvent(new TrackingEvents.RiderAssigned(offer.orderId()));
        return new AcceptResult(new AcceptResponse(offerId, offer.orderId(), "ACCEPTED"), null);
    }

    @Transactional
    public AcceptResult reject(UUID riderId, UUID offerId) {
        Offer offer=jdbc.query("SELECT order_id,rider_id FROM offers WHERE id=?",(rs,n)->
                new Offer(rs.getObject("order_id",UUID.class),rs.getObject("rider_id",UUID.class)),offerId)
                .stream().findFirst().orElseThrow(()->new ApiException(404,"Offer was not found"));
        List<Order> rows=jdbc.query("SELECT id,status,assigned_rider_id,dispatch_attempt,0.0 AS lat,0.0 AS lng FROM orders WHERE id=? FOR UPDATE",
                (rs,n)->new Order(rs.getObject("id",UUID.class),rs.getString("status"),rs.getObject("assigned_rider_id",UUID.class),rs.getInt("dispatch_attempt"),rs.getDouble("lat"),rs.getDouble("lng")),offer.orderId());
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

    private List<Candidate> eligible(UUID orderId, List<NearbyRider> nearby) {
        if (nearby.isEmpty()) return new ArrayList<>();
        java.util.Map<UUID, NearbyRider> byId = new java.util.HashMap<>(nearby.size());
        nearby.forEach(rider -> byId.put(rider.id(), rider));
        String placeholders = String.join(",", java.util.Collections.nCopies(nearby.size(), "?"));
        List<Object> args = new ArrayList<>(nearby.size() + 2);
        nearby.forEach(rider -> args.add(rider.id()));
        args.add(orderId);
        args.add(cooldownSeconds);
        String sql = "SELECT r.id,r.active_load FROM riders r WHERE r.id IN (" + placeholders + ") " +
                "AND r.active_load<r.capacity AND NOT EXISTS (SELECT 1 FROM offers o WHERE o.order_id=? " +
                "AND o.rider_id=r.id AND o.created_at>now()-(? * interval '1 second'))";
        return jdbc.query(sql, (rs, row) -> new Candidate(byId.get(rs.getObject("id", UUID.class)),
                rs.getInt("active_load")), args.toArray());
    }

    private void release(UUID riderId) {
        int changed = jdbc.update("UPDATE riders SET active_load=active_load-1 WHERE id=? AND active_load>0", riderId);
        if (changed != 1) throw new IllegalStateException("Offer slot was already released");
        wakeup.wakeStoppedOrders();
    }

    private record Order(UUID id, String status, UUID assignedRiderId, int attempt, Instant updatedAt, double lat, double lng) {
        private Order(UUID id, String status, UUID assignedRiderId, int attempt, double lat, double lng) {
            this(id, status, assignedRiderId, attempt, Instant.EPOCH, lat, lng);
        }
    }
    private record Offer(UUID orderId, UUID riderId) {}
    private record ReadyOrder(int attempt) {}
    private record Candidate(NearbyRider rider, int load) {}
    public record AcceptResponse(UUID offer_id, UUID order_id, String status) {}
    public record AcceptResult(AcceptResponse response, String error) {}
}
