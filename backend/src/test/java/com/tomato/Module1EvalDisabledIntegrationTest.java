package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.eval.enabled=false")
class Module1EvalDisabledIntegrationTest {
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
    @Autowired ConfigurableApplicationContext applicationContext;
    @LocalServerPort int port;

    @Test
    void evalActorsAreNotFoundWhenFeatureIsOff() {
        var response = http.postForEntity("http://localhost:" + port + "/api/eval/actors", Map.of(
                "riders", 0, "restaurants", 0, "customers", 0,
                "near", Map.of("lat", 12.0, "lng", 77.0), "rider_capacity", 2), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().keySet()).isEqualTo(Set.of("timestamp", "status", "error", "message", "path", "validationErrors"));
        assertThat(response.getBody()).containsEntry("status", 404).containsEntry("path", "/api/eval/actors");
    }

    @Test
    void applicationStartsWithItsConfiguredLocalEnvironment() {
        assertThat(applicationContext.isActive()).isTrue();
    }
}
