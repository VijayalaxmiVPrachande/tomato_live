package com.tomato.support;
import com.tomato.common.ApiException;
import com.tomato.tracking.TrackingService;
import java.util.List;
import java.util.UUID;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
public class SupportTools {
    private final UUID orderId,customerId; private final JdbcTemplate jdbc; private final TrackingService tracking; private final String reason;
    public SupportTools(UUID orderId,UUID customerId,JdbcTemplate jdbc,TrackingService tracking,String reason){this.orderId=orderId;this.customerId=customerId;this.jdbc=jdbc;this.tracking=tracking;this.reason=reason;}
    @Tool(description="Get the authenticated customer's order status, total, and assignment") public Object orderDetails(){return jdbc.queryForMap("SELECT id,status,total,assigned_rider_id,paid_at FROM orders WHERE id=? AND customer_id=?",orderId,customerId);}
    @Tool(description="Get the assigned rider's latest available location") public Object riderLocation(){return tracking.riderLocation(orderId,customerId);}
    @Tool(description="Get the current ETA for the authenticated customer's order") public Object eta(){return tracking.snapshot(orderId,customerId).eta();}
    @Tool(description="Get the order's status timeline") public Object orderTimeline(){return jdbc.queryForList("SELECT previous_status,new_status,changed_at FROM order_status_history WHERE order_id=? ORDER BY changed_at",orderId);}
    @Tool(description="Get Java's delay classification for this order") public String delayClassification(){return reason;}
}
