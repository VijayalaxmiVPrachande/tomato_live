package com.tomato.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.common.DeploymentEnvironmentPostProcessor;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class GeminiEnvironmentPostProcessorTest {
    @Test
    void committedConfigurationDoesNotEnableGeminiWhenKeyIsUnset() throws Exception {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        var applicationProperties = new YamlPropertySourceLoader().load("committed-application",
                new ClassPathResource("application.yml"));
        applicationProperties.forEach(environment.getPropertySources()::addLast);

        new DeploymentEnvironmentPostProcessor().postProcessEnvironment(environment, new SpringApplication());

        assertThat(environment.containsProperty("spring.ai.model.chat")).isFalse();
        assertThat(environment.getProperty("spring.ai.google.genai.api-key")).isEmpty();
        assertThat(environment.getProperty("spring.autoconfigure.exclude"))
                .contains("org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration");
    }
}
