package com.tomato.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;
    public AuthController(AuthService auth) { this.auth = auth; }

    public record RegisterRequest(@NotBlank @Email String email, @NotBlank @Size(min = 8, max = 72) String password,
                                  @NotNull Role role) {}
    public record LoginRequest(@NotBlank @Email String email, @NotBlank String password) {}
    public record UserResponse(String id, String email, Role role) {}
    public record TokenResponse(String token) {}

    @PostMapping("/register")
    @Operation(summary="Register a customer, restaurant, or rider account", description="Public registration lowercases email and rejects ADMIN role.")
    @ResponseStatus(HttpStatus.CREATED)
    public UserResponse register(@Valid @RequestBody RegisterRequest request) {
        AppUser user = auth.register(request.email(), request.password(), request.role());
        return new UserResponse(user.getId().toString(), user.getEmail(), user.getRole());
    }

    @PostMapping("/login")
    @Operation(summary="Log in", description="Returns a bearer JWT valid for 24 hours.")
    public TokenResponse login(@Valid @RequestBody LoginRequest request) {
        return new TokenResponse(auth.login(request.email(), request.password()));
    }
}
