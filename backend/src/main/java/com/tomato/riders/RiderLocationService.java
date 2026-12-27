package com.tomato.riders;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class RiderLocationService {
    public static final String POSITIONS = "riders:positions";
    public static final String LAST_SEEN = "riders:last-seen";
    private static final DefaultRedisScript<Long> PRUNE = new DefaultRedisScript<>("""
            local stale = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
            for _, rider in ipairs(stale) do
              redis.call('ZREM', KEYS[1], rider)
              redis.call('ZREM', KEYS[2], rider)
            end
            return #stale
            """, Long.class);

    private final StringRedisTemplate redis;
    private final long offlineMillis;

    public RiderLocationService(StringRedisTemplate redis,
                                @Value("${app.dispatch.offline-seconds:60}") long offlineSeconds) {
        this.redis = redis;
        this.offlineMillis = offlineSeconds * 1000;
    }

    public void update(UUID riderId, double lat, double lng) {
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180)
            throw new com.tomato.common.ApiException(400, "Location coordinates are out of range");
        String id = riderId.toString();
        byte[] member = id.getBytes(StandardCharsets.UTF_8);
        redis.executePipelined((RedisCallback<Object>) connection -> {
            connection.geoCommands().geoAdd(POSITIONS.getBytes(StandardCharsets.UTF_8),
                    new RedisGeoCommands.GeoLocation<>(member, new Point(lng, lat)));
            connection.zSetCommands().zAdd(LAST_SEEN.getBytes(StandardCharsets.UTF_8),
                    System.currentTimeMillis(), member);
            return null;
        });
    }

    public List<NearbyRider> nearby(double lat, double lng, double radiusKm) {
        long cutoff = System.currentTimeMillis() - offlineMillis;
        redis.execute(PRUNE, List.of(LAST_SEEN, POSITIONS), Long.toString(cutoff));
        var results = redis.opsForGeo().radius(POSITIONS,
                new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS)),
                RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().includeDistance().sortAscending());
        List<NearbyRider> riders = new ArrayList<>();
        if (results != null) {
            results.forEach(result -> riders.add(new NearbyRider(UUID.fromString(result.getContent().getName()),
                    result.getDistance() == null ? Double.MAX_VALUE : result.getDistance().getValue())));
        }
        return riders;
    }

    public Set<UUID> onlineRiderIds() {
        long cutoff = System.currentTimeMillis() - offlineMillis;
        redis.execute(PRUNE, List.of(LAST_SEEN, POSITIONS), Long.toString(cutoff));
        Set<String> ids = redis.opsForZSet().rangeByScore(LAST_SEEN, cutoff, Double.POSITIVE_INFINITY);
        if (ids == null || ids.isEmpty()) return Set.of();
        Set<UUID> result = new HashSet<>(ids.size());
        for (String id : ids) {
            try {
                result.add(UUID.fromString(id));
            } catch (IllegalArgumentException invalid) {
                redis.opsForZSet().remove(LAST_SEEN, id);
                redis.opsForGeo().remove(POSITIONS, id);
            }
        }
        return result;
    }

    public Location current(UUID riderId) {
        Double score = redis.opsForZSet().score(LAST_SEEN, riderId.toString());
        if (score == null || score < System.currentTimeMillis() - offlineMillis) return null;
        var points = redis.opsForGeo().position(POSITIONS, riderId.toString());
        if (points == null || points.isEmpty() || points.getFirst() == null) return null;
        return new Location(points.getFirst().getY(), points.getFirst().getX());
    }

    public record NearbyRider(UUID id, double distanceKm) {}
    public record Location(double lat, double lng) {}
}
