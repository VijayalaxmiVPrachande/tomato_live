package com.tomato.dispatch;

import com.tomato.common.ClientIpRateLimiter;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dispatch")
public class DispatchStatusController {
    private final DispatchService dispatch;
    private final JdbcTemplate jdbc;
    private final ClientIpRateLimiter rateLimiter;

    public DispatchStatusController(DispatchService dispatch, JdbcTemplate jdbc, ClientIpRateLimiter rateLimiter) {
        this.dispatch = dispatch;
        this.jdbc = jdbc;
        this.rateLimiter = rateLimiter;
    }

    @GetMapping("/status")
    @Operation(summary = "Read aggregate dispatch status", description = "Public read-only counts for ready orders, online riders, surge, batching, and rate limit settings. Does not return actor or order identifiers.")
    public Status status() {
        DispatchService.DispatchMetrics metrics = dispatch.dispatchMetrics();
        int batched = jdbc.queryForObject("SELECT count(*) FROM orders WHERE batch_id IS NOT NULL", Integer.class);
        return new Status(metrics.readyWaiting(), metrics.ridersOnline(), metrics.surgeLevel(),
                dispatch.surgeEnabled(), dispatch.batchingEnabled(), batched, rateLimiter.requestLimit());
    }

    public record Status(int ready_waiting, int riders_online, double surge_level, boolean surge_enabled,
                         boolean batching_enabled, int batched_assignments, int rate_limit_per_minute) {}
}
