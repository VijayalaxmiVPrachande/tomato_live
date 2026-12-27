package com.tomato.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AdminBootstrap implements ApplicationRunner {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final String email;
    private final String password;

    public AdminBootstrap(UserRepository users, PasswordEncoder passwords,
                          @Value("${ADMIN_EMAIL:}") String email,
                          @Value("${ADMIN_PASSWORD:}") String password) {
        this.users = users;
        this.passwords = passwords;
        this.email = email;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email == null || email.isBlank() || password == null || password.isBlank()) return;

        String normalizedEmail = AuthService.normalize(email);
        if (users.existsByEmail(normalizedEmail)) return;

        try {
            users.saveAndFlush(new AppUser(normalizedEmail, passwords.encode(password), Role.ADMIN));
        } catch (DataIntegrityViolationException race) {
            // Another app instance may have created this unique email after our check.
            if (!users.existsByEmail(normalizedEmail)) throw race;
        }
    }
}
