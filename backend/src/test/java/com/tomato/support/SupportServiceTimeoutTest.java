package com.tomato.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.tomato.tracking.TrackingService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class SupportServiceTimeoutTest {
    @Test
    void cancelsSlowModelAndReturnsTemplateFromOrderFacts() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        TrackingService tracking = mock(TrackingService.class);
        UUID customer = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(order), eq(customer)))
                .thenReturn(List.of(new SupportService.Fact("READY", null, 2)));
        when(tracking.snapshot(order, customer)).thenReturn(new TrackingService.Snapshot(order, "READY", null,
                new TrackingService.Location(12.9, 77.5), new TrackingService.Eta(null, "rider is not assigned")));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean();
        SupportService.ModelCall slowModel = (question, tools) -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
                return "late response";
            } catch (InterruptedException ex) {
                cancelled.set(true);
                interrupted.countDown();
                throw ex;
            }
        };

        SupportService service = new SupportService(jdbc, tracking, new DelayClassifier(), slowModel, 1);
        var response = service.ask(customer, order, "Where is my order?");

        assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(cancelled).isTrue();
        assertThat(response.answer()).contains("currently READY", "ETA is not available yet", "rider unavailability");
        assertThat(response.status()).isEqualTo("READY");
        assertThat(response.delay_reason()).isEqualTo("RIDER_UNAVAILABILITY");
    }
}
