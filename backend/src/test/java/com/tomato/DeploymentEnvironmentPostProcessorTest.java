package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.common.DeploymentEnvironmentPostProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

class DeploymentEnvironmentPostProcessorTest {
    @Test
    void convertsNeonUrlToJdbcAndRequiresSslWithoutExposingCredentialsAsDatasourceUrl() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("DATABASE_URL", "postgresql://neon-user:p%40ss@ep.example.neon.tech/tomato?sslmode=disable&connectTimeout=10")
                .withProperty("REDIS_URL", "rediss://redis.example:6380")
                .withProperty("RABBITMQ_URL", "amqps://rabbit.example/vhost");

        new DeploymentEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.getProperty("spring.datasource.url"))
                .isEqualTo("jdbc:postgresql://ep.example.neon.tech/tomato?connectTimeout=10&sslmode=require");
        assertThat(environment.getProperty("spring.datasource.username")).isEqualTo("neon-user");
        assertThat(environment.getProperty("spring.datasource.password")).isEqualTo("p@ss");
        assertThat(environment.getProperty("spring.data.redis.url")).isEqualTo("rediss://redis.example:6380");
        assertThat(environment.getProperty("spring.rabbitmq.addresses")).isEqualTo("amqps://rabbit.example/vhost");
    }
}
