package com.tomato.tracking;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
@Component
public class TrackingEvents {
    private final TrackingService tracking;
    public TrackingEvents(TrackingService tracking){this.tracking=tracking;}
    public record StatusChanged(UUID orderId) {}
    public record RiderAssigned(UUID orderId) {}
    @TransactionalEventListener public void status(StatusChanged event){tracking.statusCommitted(event.orderId());}
    @TransactionalEventListener public void assignment(RiderAssigned event){tracking.assignmentCommitted(event.orderId());}
}
