package com.tomato.common;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.StringUtils;

/** Maps provider URLs to the native Spring client settings without exposing credentials in logs. */
public final class DeploymentEnvironmentPostProcessor implements EnvironmentPostProcessor {
    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> properties = new LinkedHashMap<>();

        String databaseUrl = environment.getProperty("DATABASE_URL");
        if (StringUtils.hasText(databaseUrl) && !StringUtils.hasText(environment.getProperty("SPRING_DATASOURCE_URL"))) {
            if (databaseUrl.startsWith("jdbc:postgresql:")) {
                properties.put("spring.datasource.url", databaseUrl);
            } else if (databaseUrl.startsWith("postgres://") || databaseUrl.startsWith("postgresql://")) {
                addNeonDatabaseProperties(databaseUrl, environment, properties);
            }
        }

        String rabbitUrl = environment.getProperty("RABBITMQ_URL");
        if (StringUtils.hasText(rabbitUrl)) properties.put("spring.rabbitmq.addresses", rabbitUrl);

        String redisUrl = environment.getProperty("REDIS_URL");
        if (StringUtils.hasText(redisUrl)) properties.put("spring.data.redis.url", redisUrl);

        String geminiKey = environment.getProperty("GEMINI_API_KEY");
        if (StringUtils.hasText(geminiKey)) {
            properties.put("spring.ai.model.chat", "google-genai");
            properties.put("spring.ai.google.genai.api-key", geminiKey);
            properties.put("spring.ai.google.genai.chat.options.model",
                    environment.getProperty("GEMINI_MODEL", "gemini-3.8-flash"));
        } else {
            String geminiAutoConfiguration =
                    "org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration";
            String existingExclusions = environment.getProperty("spring.autoconfigure.exclude");
            properties.put("spring.autoconfigure.exclude", StringUtils.hasText(existingExclusions)
                    ? existingExclusions + "," + geminiAutoConfiguration : geminiAutoConfiguration);
        }

        if (!properties.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("externalServiceEnvironment", properties));
        }
    }

    private void addNeonDatabaseProperties(String databaseUrl, ConfigurableEnvironment environment,
                                           Map<String, Object> properties) {
        URI uri = URI.create(databaseUrl);
        StringBuilder jdbc = new StringBuilder("jdbc:postgresql://").append(uri.getHost());
        if (uri.getPort() >= 0) jdbc.append(':').append(uri.getPort());
        jdbc.append(uri.getRawPath() == null ? "/" : uri.getRawPath());
        String query = uri.getRawQuery();
        StringBuilder options = new StringBuilder();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (!pair.isBlank() && !pair.toLowerCase(java.util.Locale.ROOT).startsWith("sslmode=")) {
                    if (!options.isEmpty()) options.append('&');
                    options.append(pair);
                }
            }
        }
        if (!options.isEmpty()) options.append('&');
        options.append("sslmode=require");
        jdbc.append('?').append(options);
        properties.put("spring.datasource.url", jdbc.toString());

        String userInfo = uri.getRawUserInfo();
        if (userInfo != null) {
            int separator = userInfo.indexOf(':');
            String username = decode(separator < 0 ? userInfo : userInfo.substring(0, separator));
            String password = separator < 0 ? null : decode(userInfo.substring(separator + 1));
            if (!StringUtils.hasText(environment.getProperty("DATABASE_USERNAME")))
                properties.put("spring.datasource.username", username);
            if (password != null && !StringUtils.hasText(environment.getProperty("DATABASE_PASSWORD")))
                properties.put("spring.datasource.password", password);
        }
    }

    private String decode(String value) { return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8); }
}
