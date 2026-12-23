package com.tomato.tracking;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
public class TrackingHub {
    private final ConcurrentHashMap<UUID, Set<SseEmitter>> streams = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> riderOrders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, UUID> orderRiders = new ConcurrentHashMap<>();

    public synchronized SseEmitter subscribe(UUID orderId, Object snapshot, UUID riderId) {
        return subscribe(orderId, snapshot, riderId, () -> {});
    }

    public synchronized SseEmitter subscribe(UUID orderId, Object snapshot, UUID riderId, Runnable onClose) {
        SseEmitter emitter = new SseEmitter(0L);
        streams.computeIfAbsent(orderId, ignored -> ConcurrentHashMap.newKeySet()).add(emitter);
        if (riderId != null) associateRider(orderId, riderId);
        Runnable cleanup = () -> { if (remove(orderId, riderId, emitter)) onClose.run(); };
        emitter.onCompletion(cleanup); emitter.onTimeout(cleanup); emitter.onError(error -> cleanup.run());
        try { emitter.send(SseEmitter.event().name("snapshot").data(snapshot)); }
        catch (IOException ex) { cleanup.run(); emitter.completeWithError(ex); }
        return emitter;
    }

    public boolean hasSubscribers(UUID id) { return !streams.getOrDefault(id, Set.of()).isEmpty(); }
    public Set<UUID> activeOrders(UUID riderId) { return Set.copyOf(riderOrders.getOrDefault(riderId, Set.of())); }
    public void associateRider(UUID orderId, UUID riderId) {
        UUID previous=orderRiders.put(orderId,riderId);
        if(previous!=null&&!previous.equals(riderId)) {
            Set<UUID> previousOrders=riderOrders.get(previous);
            if(previousOrders!=null) { previousOrders.remove(orderId); if(previousOrders.isEmpty()) riderOrders.remove(previous,previousOrders); }
        }
        riderOrders.computeIfAbsent(riderId,ignored->ConcurrentHashMap.newKeySet()).add(orderId);
    }
    public void send(UUID id, String event, Object data) {
        for (SseEmitter emitter : streams.getOrDefault(id, Set.of())) {
            try { emitter.send(SseEmitter.event().name(event).data(data)); }
            catch (IOException | IllegalStateException ex) { emitter.complete(); }
        }
    }
    private boolean remove(UUID orderId, UUID riderId, SseEmitter emitter) {
        Set<SseEmitter> set = streams.get(orderId);
        boolean noStreams=set==null;
        if (set != null) { set.remove(emitter); noStreams=set.isEmpty(); if (noStreams) streams.remove(orderId, set); }
        if(!noStreams)return false;
        UUID assigned=orderRiders.remove(orderId);
        if (assigned != null) {
            Set<UUID> orders = riderOrders.get(assigned);
            if (orders != null) { orders.remove(orderId); if (orders.isEmpty()) riderOrders.remove(assigned, orders); }
        }
        return true;
    }
    @Scheduled(fixedRate = 15000)
    public void heartbeat() {
        streams.forEach((id, emitters) -> emitters.forEach(emitter -> {
            try { emitter.send(SseEmitter.event().comment("heartbeat")); }
            catch (IOException | IllegalStateException ex) { emitter.complete(); }
        }));
    }
}
