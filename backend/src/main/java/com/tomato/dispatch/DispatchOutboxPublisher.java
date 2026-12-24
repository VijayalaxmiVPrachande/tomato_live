package com.tomato.dispatch;

import com.tomato.dispatch.DispatchMessages.DispatchOrder;
import com.tomato.dispatch.DispatchMessages.OfferTimeout;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.scheduling.annotation.Async;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;

@Service
public class DispatchOutboxPublisher {
    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final TaskScheduler scheduler;
    private final AtomicBoolean retryScheduled = new AtomicBoolean();
    private volatile ScheduledFuture<?> retry;

    public DispatchOutboxPublisher(JdbcTemplate jdbc, RabbitTemplate rabbit, TaskScheduler scheduler) {
        this.jdbc = jdbc;
        this.rabbit = rabbit;
        this.scheduler = scheduler;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverAtStartup() { publishPending(); }

    @TransactionalEventListener
    @Async
    public void onCommitted(OutboxEnqueued event) { publishOne(event.id()); }

    public void publishPending() {
        List<Pending> pending = jdbc.query("SELECT id,next_publish_at FROM dispatch_outbox WHERE published_at IS NULL " +
                        "ORDER BY next_publish_at,created_at LIMIT 501",
                (rs, row) -> new Pending(rs.getObject("id", UUID.class), rs.getTimestamp("next_publish_at").toInstant()));
        if (pending.isEmpty()) return;
        Instant now=Instant.now();
        for (Pending row : pending.stream().limit(500).toList()) if (!row.nextPublishAt().isAfter(now)) publishOne(row.id());
        if(pending.size()>500) scheduleRetryIfNeeded(1);
        Pending next=pending.stream().filter(row->row.nextPublishAt().isAfter(now)).findFirst().orElse(null);
        if(next!=null) scheduleRetryIfNeeded(Math.max(1,java.time.Duration.between(now,next.nextPublishAt()).toSeconds()));
    }

    public void publishOne(UUID id) {
        int previousAttempts=0;
        try {
            Outbox row = jdbc.queryForObject("SELECT id,event_type,order_id,offer_id,attempt,publish_attempts,wake_requested " +
                            "FROM dispatch_outbox WHERE id = ? AND published_at IS NULL",
                    (rs, n) -> new Outbox(rs.getObject("id", UUID.class), rs.getString("event_type"),
                            rs.getObject("order_id", UUID.class), rs.getObject("offer_id", UUID.class),
                            rs.getInt("attempt"), rs.getInt("publish_attempts"), rs.getBoolean("wake_requested")), id);
            if (row == null) return;
            previousAttempts=row.publishAttempts();
            Object payload;
            String destination;
            if (row.type().equals("OFFER_TIMEOUT")) {
                payload = new OfferTimeout(row.orderId(), row.offerId());
                destination = DispatchRabbitConfig.TIMEOUT_DELAY;
            } else {
                payload = new DispatchOrder(row.orderId(), row.attempt(), row.wake());
                destination = row.wake() ? DispatchRabbitConfig.READY : switch (row.attempt()) {
                    case 1 -> DispatchRabbitConfig.DELAY_5;
                    case 2 -> DispatchRabbitConfig.DELAY_10;
                    case 3 -> DispatchRabbitConfig.DELAY_20;
                    case 0 -> DispatchRabbitConfig.READY;
                    default -> DispatchRabbitConfig.DELAY_30;
                };
            }
            CorrelationData confirmation = new CorrelationData(row.id().toString());
            rabbit.convertAndSend(destination, payload, confirmation);
            var confirmed = confirmation.getFuture().get(10, TimeUnit.SECONDS);
            if (!confirmed.isAck() || confirmation.getReturned() != null)
                throw new IllegalStateException("RabbitMQ did not confirm dispatch publication");
            jdbc.update("UPDATE dispatch_outbox SET published_at=now(), publish_attempts=publish_attempts+1, " +
                    "last_error=NULL WHERE id=? AND published_at IS NULL", id);
        } catch (Exception ex) {
            jdbc.update("UPDATE dispatch_outbox SET publish_attempts=publish_attempts+1, " +
                            "next_publish_at=now() + (LEAST(30, POWER(2, LEAST(publish_attempts, 5))) * interval '1 second'), " +
                            "last_error=? WHERE id=? AND published_at IS NULL",
                    shortError(ex), id);
            scheduleRetryIfNeeded(Math.min(30,1L << Math.min(previousAttempts,5)));
        }
    }

    private void scheduleRetryIfNeeded(long delaySeconds) {
        if (!retryScheduled.compareAndSet(false, true)) return;
        retry = scheduler.schedule(() -> {
            retryScheduled.set(false);
            publishPending();
        }, Instant.now().plusSeconds(delaySeconds));
    }

    private String shortError(Exception ex) {
        String text = ex.getClass().getSimpleName() + ": " + String.valueOf(ex.getMessage());
        return text.length() <= 1000 ? text : text.substring(0, 1000);
    }

    private record Outbox(UUID id, String type, UUID orderId, UUID offerId, int attempt, int publishAttempts, boolean wake) {}
    private record Pending(UUID id, Instant nextPublishAt) {}
}
