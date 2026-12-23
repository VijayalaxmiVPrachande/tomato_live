package com.tomato.support;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.Operation;
@RestController @RequestMapping("/api/support")
public class SupportController {
    private final SupportService service;
    public SupportController(SupportService service){this.service=service;}
    public record AskRequest(@NotNull UUID order_id,@NotBlank @Size(max=2000) String question){}
    public record AskResponse(String answer,String status,String delay_reason,Integer eta_minutes){}
    @PostMapping("/ask") @Operation(summary="Ask for help with an order",description="The order must belong to the authenticated customer. Returns a model answer or a data-grounded template, plus Java-derived status and delay reason.")
    public AskResponse ask(@AuthenticationPrincipal UUID customer,@Valid @RequestBody AskRequest request){return service.ask(customer,request.order_id(),request.question());}
}
