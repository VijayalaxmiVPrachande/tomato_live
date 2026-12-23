package com.tomato.dispatch;

import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class DispatchOutbox {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    public DispatchOutbox(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    public UUID dispatch(UUID orderId, int attempt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO dispatch_outbox (id,event_type,order_id,attempt) VALUES (?,'DISPATCH_ORDER',?,?)",
                id, orderId, attempt);
        events.publishEvent(new OutboxEnqueued(id));
        return id;
    }

    public UUID timeout(UUID orderId, UUID offerId) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO dispatch_outbox (id,event_type,order_id,offer_id) VALUES (?,'OFFER_TIMEOUT',?,?)",
                id, orderId, offerId);
        events.publishEvent(new OutboxEnqueued(id));
        return id;
    }
}
