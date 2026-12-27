package com.tomato.common;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ClientIpRateLimiter {
    private record Window(long startedAtMillis, int count) {}

    private final int requestLimit;
    private final long windowMillis;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong calls = new AtomicLong();

    public ClientIpRateLimiter(
            @Value("${app.rate-limit.requests-per-minute:120}") int requestLimit,
            @Value("${app.rate-limit.window-seconds:60}") long windowSeconds) {
        this.requestLimit = Math.max(1, requestLimit);
        this.windowMillis = Math.max(1, windowSeconds) * 1000L;
    }

    public boolean allow(String clientIp) {
        long now = System.currentTimeMillis();
        AtomicBoolean allowed = new AtomicBoolean();
        windows.compute(clientIp, (ignored, current) -> {
            if (current == null || now - current.startedAtMillis() >= windowMillis) {
                allowed.set(true);
                return new Window(now, 1);
            }
            if (current.count() >= requestLimit) return current;
            allowed.set(true);
            return new Window(current.startedAtMillis(), current.count() + 1);
        });
        if ((calls.incrementAndGet() & 1023) == 0) {
            windows.entrySet().removeIf(entry -> now - entry.getValue().startedAtMillis() >= windowMillis);
        }
        return allowed.get();
    }

    public int requestLimit() { return requestLimit; }
}
