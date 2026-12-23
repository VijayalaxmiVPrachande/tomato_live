package com.tomato.support;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.StringUtils;

/** Adds Spring AI's Gemini properties only when the deployment supplied a real key. */
public final class GeminiEnvironmentPostProcessor implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String key = environment.getProperty("GEMINI_API_KEY");
        if (!StringUtils.hasText(key)) return;

        String model = environment.getProperty("GEMINI_MODEL", "gemini-3.8-flash");
        environment.getPropertySources().addFirst(new MapPropertySource("configuredGemini",
                Map.of("spring.ai.model.chat", "google-genai",
                        "spring.ai.google.genai.api-key", key,
                        "spring.ai.google.genai.chat.options.model", model)));
    }
}
