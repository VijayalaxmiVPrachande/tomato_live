package com.tomato.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientIpRateLimiterTest {
    @Test
    void allowsConfiguredRequestsPerEndpointAndClientIp() {
        ClientIpRateLimiter limiter = new ClientIpRateLimiter(2, 60);

        assertThat(limiter.allow("203.0.113.8")).isTrue();
        assertThat(limiter.allow("203.0.113.8")).isTrue();
        assertThat(limiter.allow("203.0.113.8")).isFalse();
        assertThat(limiter.allow("203.0.113.9")).isTrue();
    }

    @Test
    void limitsOnlyTheThreeNamedPostRoutes() {
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/auth/login")).isTrue();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/auth/register")).isTrue();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/support/ask")).isTrue();

        assertThat(ApiRateLimitFilter.isLimitedEndpoint("GET", "/api/auth/login")).isFalse();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/orders")).isFalse();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/riders/123/location")).isFalse();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("GET", "/api/riders/123/offers")).isFalse();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("POST", "/api/eval/actors")).isFalse();
        assertThat(ApiRateLimitFilter.isLimitedEndpoint("GET", "/api/orders/123/track")).isFalse();
    }
}
