package com.tomato.dispatch;

import com.tomato.common.ApiException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/riders/{id}/offers")
public class DispatchController {
    private final JdbcTemplate jdbc;
    private final DispatchService dispatch;

    public DispatchController(JdbcTemplate jdbc, DispatchService dispatch) { this.jdbc = jdbc; this.dispatch = dispatch; }

    public record Offer(UUID offer_id, UUID order_id) {}
    public record Offers(List<Offer> offers) {}

    @GetMapping
    @Operation(summary="List rider offers", description="Returns only pending and unexpired offers for the authenticated rider.")
    public Offers list(@AuthenticationPrincipal UUID actorId, Authentication authentication, @PathVariable UUID id) {
        authorize(actorId, role(authentication), id);
        return new Offers(jdbc.query("SELECT id,order_id FROM offers WHERE rider_id=? AND status='PENDING' " +
                        "AND expires_at>now() ORDER BY created_at,id",
                (rs, n) -> new Offer(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class)), id));
    }

    @PostMapping("/{offerId}/accept")
    @Operation(summary="Accept a rider offer", description="Accepts a pending offer before expiry and assigns the rider without changing READY order status.")
    public DispatchService.AcceptResponse accept(@AuthenticationPrincipal UUID actorId, Authentication authentication,
                                                  @PathVariable UUID id, @PathVariable UUID offerId) {
        authorize(actorId, role(authentication), id);
        DispatchService.AcceptResult result = dispatch.accept(id, offerId);
        if (result.error() != null) throw new ApiException(409, result.error());
        return result.response();
    }

    @PostMapping("/{offerId}/reject")
    @Operation(summary="Reject a rider offer", description="Rejects a pending offer and releases its reserved rider slot once.")
    public DispatchService.AcceptResponse reject(@AuthenticationPrincipal UUID actorId, Authentication authentication,
                                                  @PathVariable UUID id, @PathVariable UUID offerId) {
        authorize(actorId, role(authentication), id);
        DispatchService.AcceptResult result=dispatch.reject(id,offerId);
        if(result.error()!=null) throw new ApiException(409,result.error());
        return result.response();
    }

    private void authorize(UUID actorId, String role, UUID pathRiderId) {
        if (!role.equals("RIDER")) throw new ApiException(403, "Only riders can access rider offers");
        if (!actorId.equals(pathRiderId)) throw new ApiException(403, "Rider may access only their own offers");
    }

    private String role(Authentication authentication) {
        return authentication.getAuthorities().stream().findFirst().orElseThrow().getAuthority().substring(5);
    }
}
