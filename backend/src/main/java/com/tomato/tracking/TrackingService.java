package com.tomato.tracking;

import com.tomato.common.ApiException;
import com.tomato.riders.RiderLocationService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class TrackingService {
    private final JdbcTemplate jdbc;
    private final RiderLocationService locations;
    private final TrackingHub hub;
    private final ConcurrentHashMap<UUID, Data> activeData = new ConcurrentHashMap<>();
    private final double roadFactor, speedKmh;
    private final int prepMinutes;

    public TrackingService(JdbcTemplate jdbc, RiderLocationService locations, TrackingHub hub,
                           @Value("${app.tracking.road-factor:1.3}") double roadFactor,
                           @Value("${app.tracking.speed-km-per-hour:25}") double speedKmh,
                           @Value("${app.tracking.prep-minutes:15}") int prepMinutes) {
        this.jdbc=jdbc; this.locations=locations; this.hub=hub; this.roadFactor=roadFactor; this.speedKmh=speedKmh; this.prepMinutes=prepMinutes;
    }
    public SseEmitter subscribe(UUID orderId, UUID customerId) {
        Data data = data(orderId, customerId);
        activeData.put(orderId, data);
        return hub.subscribe(orderId, snapshot(data), data.riderId(), () -> activeData.remove(orderId, data));
    }
    public Snapshot snapshot(UUID orderId, UUID customerId) { return snapshot(data(orderId, customerId)); }
    public RiderLocation riderLocation(UUID orderId, UUID customerId) {
        Data d=data(orderId,customerId);
        if(d.riderId()==null) return null;
        var current=locations.current(d.riderId());
        return current==null?null:new RiderLocation(current.lat(),current.lng());
    }
    public void statusCommitted(UUID orderId) {
        if (!hub.hasSubscribers(orderId)) return;
        Data data = data(orderId, null);
        activeData.put(orderId, data);
        hub.send(orderId, "status", data.status()); hub.send(orderId, "eta", eta(data));
    }
    public void assignmentCommitted(UUID orderId) {
        if (!hub.hasSubscribers(orderId)) return;
        Data data = data(orderId, null);
        activeData.put(orderId, data);
        if(data.riderId()!=null) hub.associateRider(orderId,data.riderId());
        hub.send(orderId, "assignment", data.riderId()); hub.send(orderId, "eta", eta(data));
    }
    public void locationPing(UUID riderId, double lat, double lng) {
        for (UUID id : hub.activeOrders(riderId)) {
            if (!hub.hasSubscribers(id)) continue;
            Data data = activeData.get(id);
            if (data == null) continue;
            RiderLocationService.Location current = new RiderLocationService.Location(lat, lng);
            hub.send(id, "location", current);
            hub.send(id, "eta", eta(data, current));
        }
    }
    private Snapshot snapshot(Data data) { return new Snapshot(data.orderId(), data.status(), data.riderId(), data.location(), eta(data)); }
    private Eta eta(Data d) {
        if (d.riderId() == null) return new Eta(null, "rider is not assigned");
        var rider = locations.current(d.riderId());
        if (rider == null) return new Eta(null, "rider location is unavailable");
        return eta(d, rider);
    }
    private Eta eta(Data d, RiderLocationService.Location rider) {
        if (d.riderId() == null) return new Eta(null, "rider is not assigned");
        double km;
        if (d.status().equals("PICKED_UP")) km = distance(rider.lat(), rider.lng(), d.deliveryLat(), d.deliveryLng());
        else km = distance(rider.lat(), rider.lng(), d.restaurantLat(), d.restaurantLng()) +
                distance(d.restaurantLat(), d.restaurantLng(), d.deliveryLat(), d.deliveryLng());
        int minutes = (int)Math.ceil(km * roadFactor / speedKmh * 60);
        if (!d.status().equals("PICKED_UP") && d.prepStarted() != null)
            minutes += Math.max(0, prepMinutes - (int)((Instant.now().toEpochMilli()-d.prepStarted().toEpochMilli())/60000));
        return new Eta(minutes, null);
    }
    private double distance(double aLat,double aLng,double bLat,double bLng) {
        double p1=Math.toRadians(aLat), p2=Math.toRadians(bLat), dp=p2-p1, dl=Math.toRadians(bLng-aLng);
        double x=Math.sin(dp/2)*Math.sin(dp/2)+Math.cos(p1)*Math.cos(p2)*Math.sin(dl/2)*Math.sin(dl/2);
        return 6371*2*Math.atan2(Math.sqrt(x),Math.sqrt(1-x));
    }
    private Data data(UUID id, UUID owner) {
        List<Data> rows=jdbc.query("SELECT o.id,o.customer_id,o.status,o.assigned_rider_id,ST_Y(o.delivery_location::geometry) dy,ST_X(o.delivery_location::geometry) dx,ST_Y(r.location::geometry) ry,ST_X(r.location::geometry) rx,(SELECT min(h.changed_at) FROM order_status_history h WHERE h.order_id=o.id AND h.new_status='ACCEPTED') prep FROM orders o JOIN restaurants r ON r.id=o.restaurant_id WHERE o.id=?", (rs,n)->new Data(rs.getObject("id",UUID.class),rs.getObject("customer_id",UUID.class),rs.getString("status"),rs.getObject("assigned_rider_id",UUID.class),rs.getDouble("dy"),rs.getDouble("dx"),rs.getDouble("ry"),rs.getDouble("rx"),rs.getTimestamp("prep")==null?null:rs.getTimestamp("prep").toInstant()), id);
        if(rows.isEmpty()) throw new ApiException(404,"Order was not found");
        Data d=rows.getFirst(); if(owner!=null&&!d.customerId().equals(owner)) throw new ApiException(403,"Order belongs to another customer"); return d;
    }
    private record Data(UUID orderId,UUID customerId,String status,UUID riderId,double deliveryLat,double deliveryLng,double restaurantLat,double restaurantLng,Instant prepStarted) { Location location(){return new Location(deliveryLat,deliveryLng);} }
    public record Snapshot(UUID order_id,String status,UUID rider_id,Location delivery_location,Eta eta) {}
    public record Eta(Integer minutes,String unavailable_reason) {}
    public record Location(double lat,double lng) {}
    public record RiderLocation(double lat,double lng) {}
}
