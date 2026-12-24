package com.tomato.riders;

import com.tomato.common.ApiException;
import com.tomato.dispatch.DispatchWakeup;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.tomato.tracking.TrackingService;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {
    private final RiderLocationService locations;
    private final TrackingService tracking;
    private final DispatchWakeup dispatchWakeup;
    public RiderLocationController(RiderLocationService locations, TrackingService tracking, DispatchWakeup dispatchWakeup) {
        this.locations = locations; this.tracking = tracking; this.dispatchWakeup = dispatchWakeup;
    }

    public record LocationRequest(@NotNull @DecimalMin("-90.0") @DecimalMax("90.0") Double lat,
                                  @NotNull @DecimalMin("-180.0") @DecimalMax("180.0") Double lng) {}

    @PostMapping("/{id}/location")
    @Operation(summary="Update rider location", description="Writes the rider's WGS84 position and heartbeat to Redis; only the matching rider may call it.")
    public Map<String, String> update(@AuthenticationPrincipal UUID actorId, Authentication authentication,
                                      @PathVariable UUID id, @Valid @RequestBody LocationRequest request) {
        String role = authentication.getAuthorities().stream().findFirst().orElseThrow().getAuthority().substring(5);
        if (!role.equals("RIDER")) throw new ApiException(403, "Only riders can update a rider location");
        if (!actorId.equals(id)) throw new ApiException(403, "Rider may update only their own location");
        locations.update(id, request.lat(), request.lng());
        dispatchWakeup.wakeStoppedOrders();
        tracking.locationPing(id, request.lat(), request.lng());
        return Map.of("status", "ok");
    }
}
