package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.codec.Hex;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.eval.enabled=true", "app.jwt.secret=module-one-integration-test-secret-32-bytes"})
class Module1EnabledIntegrationTest {
    private static final String TEST_JWT_SECRET = "module-one-integration-test-secret-32-bytes";
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("tomato_test").withUsername("tomato").withPassword("tomato");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @Autowired TestRestTemplate http;
    @LocalServerPort int port;

    @Test
    void registerAndLoginReturnsUsableJwt() {
        String email = email();
        var register = http.postForEntity(url("/api/auth/register"), Map.of(
                "email", email.toUpperCase(), "password", "strong-password-123", "role", "CUSTOMER"), Map.class);
        assertThat(register.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(register.getBody()).containsEntry("email", email);

        var login = http.postForEntity(url("/api/auth/login"), Map.of(
                "email", email, "password", "strong-password-123"), Map.class);
        assertThat(login.getStatusCode()).isEqualTo(HttpStatus.OK);
        String token = (String) login.getBody().get("token");
        assertThat(token).isNotBlank();
        assertThat(adminProbe(token).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void wrongPasswordAndUnknownEmailReturn401() {
        String email = email();
        register(email);
        var wrongPassword = http.postForEntity(url("/api/auth/login"), Map.of(
                "email", email, "password", "incorrect-password"), Map.class);
        assertThat(wrongPassword.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(wrongPassword.getBody(), 401, "/api/auth/login");

        var unknownEmail = http.postForEntity(url("/api/auth/login"), Map.of(
                "email", email(), "password", "strong-password-123"), Map.class);
        assertThat(unknownEmail.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(unknownEmail.getBody(), 401, "/api/auth/login");
    }

    @Test
    void invalidOrMissingAuthFieldsReturn400() {
        var missingEmail = http.postForEntity(url("/api/auth/register"), Map.of(
                "password", "strong-password-123", "role", "CUSTOMER"), Map.class);
        assertThat(missingEmail.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(missingEmail.getBody(), 400, "/api/auth/register");

        var invalidEmail = http.postForEntity(url("/api/auth/register"), Map.of(
                "email", "not-an-email", "password", "strong-password-123", "role", "CUSTOMER"), Map.class);
        assertThat(invalidEmail.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(invalidEmail.getBody(), 400, "/api/auth/register");

        var missingPassword = http.postForEntity(url("/api/auth/login"), Map.of("email", email()), Map.class);
        assertThat(missingPassword.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(missingPassword.getBody(), 400, "/api/auth/login");

        var missingRole = http.postForEntity(url("/api/auth/register"), Map.of(
                "email", email(), "password", "strong-password-123"), Map.class);
        assertThat(missingRole.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(missingRole.getBody(), 400, "/api/auth/register");
    }

    @Test
    void tamperedAndExpiredTokensReturn401() {
        String email = email();
        register(email);
        String token = login(email);
        int signatureStart = token.lastIndexOf('.') + 1;
        int tamperIndex = signatureStart + Math.min(8, token.length() - signatureStart - 1);
        char original = token.charAt(tamperIndex);
        char replacement = original == 'a' ? 'b' : 'a';
        String tampered = token.substring(0, tamperIndex) + replacement + token.substring(tamperIndex + 1);
        assertUnauthorizedToken(tampered);

        String expired = Jwts.builder().subject(java.util.UUID.randomUUID().toString()).claim("role", "CUSTOMER")
                .issuedAt(Date.from(Instant.now().minusSeconds(120)))
                .expiration(Date.from(Instant.now().minusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(TEST_JWT_SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        assertUnauthorizedToken(expired);
    }

    @Test
    void publicAdminRegistrationIsRejected() {
        var response = http.postForEntity(url("/api/auth/register"), Map.of(
                "email", email(), "password", "strong-password-123", "role", "ADMIN"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(response.getBody(), 400, "/api/auth/register");
    }

    @Test
    void duplicateEmailIsRejectedEvenWhenCaseDiffers() {
        String email = email();
        register(email);
        var response = http.postForEntity(url("/api/auth/register"), Map.of(
                "email", email.toUpperCase(), "password", "another-password-123", "role", "RIDER"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(response.getBody(), 409, "/api/auth/register");
    }

    @Test
    void unauthorizedAndForbiddenUseCommonErrorShape() {
        var unauthorized = http.getForEntity(url("/api/admin/probe"), Map.class);
        assertThat(unauthorized.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(unauthorized.getBody(), 401, "/api/admin/probe");

        String email = email();
        register(email);
        String token = login(email);
        var forbidden = adminProbe(token);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertErrorShape(forbidden.getBody(), 403, "/api/admin/probe");
    }

    @Test
    void evalActorsReturnExactShapeAndTokensAuthenticate() {
        var response = http.postForEntity(url("/api/eval/actors"), Map.of(
                "riders", 1, "restaurants", 1, "customers", 1,
                "near", Map.of("lat", 12.9716, "lng", 77.5946), "rider_capacity", 2), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody().keySet()).containsExactlyInAnyOrder("riders", "restaurants", "customers");
        Map<String, Object> rider = (Map<String, Object>) ((java.util.List<?>) response.getBody().get("riders")).getFirst();
        Map<String, Object> restaurant = (Map<String, Object>) ((java.util.List<?>) response.getBody().get("restaurants")).getFirst();
        Map<String, Object> customer = (Map<String, Object>) ((java.util.List<?>) response.getBody().get("customers")).getFirst();
        assertThat(rider.keySet()).containsExactlyInAnyOrder("id", "token", "capacity");
        assertThat(restaurant.keySet()).containsExactlyInAnyOrder("id", "token");
        assertThat(customer.keySet()).containsExactlyInAnyOrder("id", "token");
        assertThat(rider.get("capacity")).isEqualTo(2);
        assertThat(adminProbe((String) rider.get("token")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(adminProbe((String) restaurant.get("token")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(adminProbe((String) customer.get("token")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void invalidEvalCountsReturn400() {
        var response = http.postForEntity(url("/api/eval/actors"), Map.of(
                "riders", 501, "restaurants", 0, "customers", 0,
                "near", Map.of("lat", 12.0, "lng", 77.0), "rider_capacity", 2), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(response.getBody(), 400, "/api/eval/actors");
    }

    @Test
    void docsAndHealthAreReachable() {
        ResponseEntity<String> docs = http.getForEntity(url("/docs"), String.class);
        assertThat(docs.getStatusCode().is2xxSuccessful() || docs.getStatusCode().is3xxRedirection()).isTrue();
        var health = http.getForEntity(url("/health"), Map.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(health.getBody()).containsEntry("status", "UP");
    }

    @Test
    void loginRegisterAndSupportAreLimitedPerClientIpWithCommon429Body() {
        String unknownEmail = email();
        String loginIp = "198.51.100.41, 198.51.100.99";
        for (int i = 0; i < 120; i++) {
            var response = postFromIp("/api/auth/login", Map.of("email", unknownEmail, "password", "wrong-password"),
                    loginIp, null);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        }
        var loginLimited = postFromIp("/api/auth/login", Map.of("email", unknownEmail, "password", "wrong-password"),
                "198.51.100.41, 203.0.113.77", null);
        assertThat(loginLimited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertErrorShape(loginLimited.getBody(), 429, "/api/auth/login");
        assertThat(postFromIp("/api/auth/login", Map.of("email", unknownEmail, "password", "wrong-password"),
                "198.51.100.42", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        String duplicateEmail = email();
        register(duplicateEmail);
        String registerIp = "198.51.100.43";
        Map<String, Object> duplicateRegistration = Map.of("email", duplicateEmail,
                "password", "strong-password-123", "role", "CUSTOMER");
        for (int i = 0; i < 120; i++) {
            assertThat(postFromIp("/api/auth/register", duplicateRegistration, registerIp, null).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
        }
        var registerLimited = postFromIp("/api/auth/register", duplicateRegistration, registerIp, null);
        assertThat(registerLimited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertErrorShape(registerLimited.getBody(), 429, "/api/auth/register");

        String customerEmail = email();
        register(customerEmail);
        String supportToken = login(customerEmail);
        String supportIp = "198.51.100.44";
        for (int i = 0; i < 120; i++) {
            assertThat(postFromIp("/api/support/ask", Map.of(), supportIp, supportToken).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
        var supportLimited = postFromIp("/api/support/ask", Map.of(), supportIp, supportToken);
        assertThat(supportLimited.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertErrorShape(supportLimited.getBody(), 429, "/api/support/ask");
    }

    private ResponseEntity<Map> adminProbe(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return http.exchange(url("/api/admin/probe"), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
    }

    private ResponseEntity<Map> postFromIp(String path, Map<String, Object> body, String ip, String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Forwarded-For", ip);
        if (token != null) headers.setBearerAuth(token);
        return http.exchange(url(path), HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private void assertUnauthorizedToken(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        var response = http.exchange(url("/api/admin/probe"), HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(response.getBody(), 401, "/api/admin/probe");
    }

    private String login(String email) {
        Map body = http.postForObject(url("/api/auth/login"), Map.of(
                "email", email, "password", "strong-password-123"), Map.class);
        return (String) body.get("token");
    }

    private void register(String email) {
        http.postForEntity(url("/api/auth/register"), Map.of(
                "email", email, "password", "strong-password-123", "role", "CUSTOMER"), Map.class);
    }

    private String url(String path) { return "http://localhost:" + port + path; }
    private String email() { return "user-" + java.util.UUID.randomUUID() + "@example.test"; }

    private void assertErrorShape(Map body, int status, String path) {
        assertThat(body.keySet()).isEqualTo(Set.of("timestamp", "status", "error", "message", "path", "validationErrors"));
        assertThat(body).containsEntry("status", status).containsEntry("path", path);
        assertThat(body.get("timestamp")).isNotNull();
        assertThat(body.get("error")).isInstanceOf(String.class);
        assertThat(body.get("message")).isInstanceOf(String.class);
        assertThat(body.get("validationErrors")).isInstanceOf(Map.class);
    }
}
