package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.auth.AdminBootstrap;
import com.tomato.auth.AppUser;
import com.tomato.auth.AuthService;
import com.tomato.auth.Role;
import com.tomato.auth.UserRepository;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ADMIN_EMAIL=Root.Admin@Example.Test",
        "ADMIN_PASSWORD=admin-startup-password-123",
        "app.jwt.secret=admin-bootstrap-test-secret-key-at-least-32-bytes"
})
class AdminBootstrapIntegrationTest {
    private static final String ADMIN_EMAIL = "root.admin@example.test";
    private static final String ADMIN_PASSWORD = "admin-startup-password-123";

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("tomato_admin_test").withUsername("tomato").withPassword("tomato");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired TestRestTemplate http;
    @Autowired UserRepository users;
    @Autowired AdminBootstrap bootstrap;
    @Autowired PasswordEncoder passwords;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @LocalServerPort int port;

    @Test
    void provisionedAdminCanLogIn() {
        var response = http.postForEntity(url("/api/auth/login"), Map.of(
                "email", ADMIN_EMAIL.toUpperCase(), "password", ADMIN_PASSWORD), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("token");
        AppUser admin = users.findByEmail(ADMIN_EMAIL).orElseThrow();
        assertThat(admin.getRole()).isEqualTo(Role.ADMIN);
        assertThat(admin.getPasswordHash()).startsWith("$2");
    }

    @Test
    void runningStartupProvisioningAgainLeavesExistingAdminUnchanged() throws Exception {
        AppUser before = users.findByEmail(ADMIN_EMAIL).orElseThrow();
        String originalHash = before.getPasswordHash();
        UUID originalId = before.getId();

        bootstrap.run(new DefaultApplicationArguments(new String[0]));

        AppUser after = users.findByEmail(ADMIN_EMAIL).orElseThrow();
        assertThat(after.getId()).isEqualTo(originalId);
        assertThat(after.getRole()).isEqualTo(Role.ADMIN);
        assertThat(after.getPasswordHash()).isEqualTo(originalHash);
        assertThat(passwords.matches(ADMIN_PASSWORD, after.getPasswordHash())).isTrue();
    }

    @Test
    void adminCanCancelPlacedOrder() {
        AppUser customer = auth.register("customer-" + UUID.randomUUID() + "@example.test",
                "customer-password-123", Role.CUSTOMER);
        AppUser restaurant = auth.register("restaurant-" + UUID.randomUUID() + "@example.test",
                "restaurant-password-123", Role.RESTAURANT);
        jdbc.update("INSERT INTO restaurants (id, location) VALUES (?, ST_SetSRID(ST_MakePoint(77.5946, 12.9716), 4326)::geography)",
                restaurant.getId());

        HttpHeaders customerHeaders = bearer(auth.tokenFor(customer));
        customerHeaders.set("Idempotency-Key", UUID.randomUUID().toString());
        var created = http.postForEntity(url("/api/orders"), new HttpEntity<>(Map.of(
                "restaurant_id", restaurant.getId().toString(),
                "items", new Object[]{Map.of("name", "Meal", "qty", 1, "price", 100)},
                "delivery_location", Map.of("lat", 12.9717, "lng", 77.5947)), customerHeaders), Map.class);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orderId = (String) created.getBody().get("id");
        assertThat(created.getBody()).containsEntry("status", "PLACED");

        String adminToken = auth.login(ADMIN_EMAIL, ADMIN_PASSWORD);
        var cancelled = http.exchange(url("/api/orders/" + orderId + "/status"), HttpMethod.POST,
                new HttpEntity<>(Map.of("status", "CANCELLED"), bearer(adminToken)), Map.class);

        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancelled.getBody()).containsEntry("status", "CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class,
                UUID.fromString(orderId))).isEqualTo("CANCELLED");
    }

    private HttpHeaders bearer(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private String url(String path) { return "http://localhost:" + port + path; }
}
