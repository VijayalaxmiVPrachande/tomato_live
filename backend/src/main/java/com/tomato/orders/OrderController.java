package com.tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService orders;
    private final OrderRequestParser requestParser;

    public OrderController(OrderService orders, OrderRequestParser requestParser) {
        this.orders = orders;
        this.requestParser = requestParser;
    }

    public record ItemRequest(String name, int qty, Long price) {}
    public record LocationRequest(Double lat, Double lng) {}
    public record CreateOrderRequest(UUID restaurant_id, List<ItemRequest> items,
                                     LocationRequest delivery_location, Long total) {}
    public record ChangeStatusRequest(@NotNull OrderStatus status) {}
    public record ItemResponse(String name, int qty, long price) {}
    public record LocationResponse(double lat, double lng) {}
    public record OrderResponse(UUID id, OrderStatus status, long total, UUID customer_id,
                                UUID restaurant_id, UUID assigned_rider_id, Instant paid_at,
                                LocationResponse delivery_location, List<ItemResponse> items, UUID batch_id) {}

    @PostMapping
    @Operation(summary="Create an idempotent order", description="The customer must send Idempotency-Key. Accepts common aliases for restaurant, item and delivery fields. Item prices are whole-number units; the order starts PLACED and unpaid.")
    public ResponseEntity<OrderResponse> create(@AuthenticationPrincipal UUID customerId,
                                                @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                                @RequestBody JsonNode body) {
        CreateOrderRequest request = requestParser.parse(body);
        OrderService.CreateResult result = orders.create(customerId, key, request);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary="Get an order", description="Available to its customer, restaurant, assigned rider, or admin.")
    public OrderResponse get(@AuthenticationPrincipal UUID actorId, Authentication authentication,
                             @PathVariable UUID id) {
        return orders.get(id, actorId, role(authentication));
    }

    @PostMapping("/{id}/status")
    @Operation(summary="Change order status", description="Enforces role, ownership, payment, and state-machine rules.")
    public OrderResponse changeStatus(@AuthenticationPrincipal UUID actorId, Authentication authentication,
                                      @PathVariable UUID id, @Valid @RequestBody ChangeStatusRequest request) {
        return orders.changeStatus(id, actorId, role(authentication), request.status());
    }

    private String role(Authentication authentication) {
        return authentication.getAuthorities().stream().findFirst().orElseThrow().getAuthority().substring(5);
    }
}
