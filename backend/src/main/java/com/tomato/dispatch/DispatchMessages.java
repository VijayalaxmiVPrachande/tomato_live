package com.tomato.dispatch;

import java.util.UUID;

public final class DispatchMessages {
    private DispatchMessages() {}
    public record DispatchOrder(UUID orderId, int attempt, boolean wake) {
        public DispatchOrder(UUID orderId, int attempt) { this(orderId, attempt, false); }
    }
    public record OfferTimeout(UUID orderId, UUID offerId) {}
}
