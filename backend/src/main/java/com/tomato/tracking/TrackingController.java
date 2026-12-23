package com.tomato.tracking;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import io.swagger.v3.oas.annotations.Operation;
@RestController
@RequestMapping("/api/orders")
public class TrackingController {
    private final TrackingService tracking;
    public TrackingController(TrackingService tracking){this.tracking=tracking;}
    @GetMapping(value="/{id}/track", produces="text/event-stream")
    @Operation(summary="Track an order over SSE",description="Only the owning customer may connect. Sends snapshot first, then status, assignment, location, and eta events. Heartbeat comments are sent every 15 seconds.")
    public SseEmitter track(@PathVariable UUID id,@AuthenticationPrincipal UUID customer){return tracking.subscribe(id,customer);}
}
