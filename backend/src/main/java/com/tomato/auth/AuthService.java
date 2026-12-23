package com.tomato.auth;

import com.tomato.common.ApiException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthService {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final byte[] jwtSecret;

    public AuthService(UserRepository users, PasswordEncoder passwords,
                       @Value("${app.jwt.secret}") String jwtSecret) {
        this.users = users;
        this.passwords = passwords;
        this.jwtSecret = jwtSecret.getBytes(StandardCharsets.UTF_8);
    }

    @Transactional
    public AppUser register(String email, String password, Role role) {
        String normalized = normalize(email);
        if (role == Role.ADMIN) throw new ApiException(400, "ADMIN cannot be registered publicly");
        if (users.existsByEmail(normalized)) throw new ApiException(409, "Email is already registered");
        try {
            return users.saveAndFlush(new AppUser(normalized, passwords.encode(password), role));
        } catch (org.springframework.dao.DataIntegrityViolationException ex) {
            throw new ApiException(409, "Email is already registered");
        }
    }

    @Transactional(readOnly = true)
    public String login(String email, String password) {
        AppUser user = users.findByEmail(normalize(email))
                .filter(found -> passwords.matches(password, found.getPasswordHash()))
                .orElseThrow(() -> new ApiException(401, "Invalid email or password"));
        return tokenFor(user);
    }

    public String tokenFor(AppUser user) {
        Instant now = Instant.now();
        return Jwts.builder().subject(user.getId().toString()).claim("role", user.getRole().name())
                .issuedAt(Date.from(now)).expiration(Date.from(now.plusSeconds(86_400)))
                .signWith(Keys.hmacShaKeyFor(jwtSecret)).compact();
    }

    public static String normalize(String email) { return email.trim().toLowerCase(java.util.Locale.ROOT); }
}
