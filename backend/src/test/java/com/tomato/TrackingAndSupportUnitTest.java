package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.tomato.support.DelayClassifier;
import com.tomato.support.SupportService;
import com.tomato.tracking.TrackingService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import com.tomato.tracking.TrackingHub;

class TrackingAndSupportUnitTest {
    @Test void delayClassificationUsesJavaFacts() {
        var classifier = new DelayClassifier();
        assertThat(classifier.classify("READY", false, false, 0, null)).isEqualTo("RIDER_ASSIGNMENT_DELAY");
        assertThat(classifier.classify("READY", false, false, 2, null)).isEqualTo("RIDER_UNAVAILABILITY");
        assertThat(classifier.classify("PICKED_UP", true, true, 0, 35)).isEqualTo("DELIVERY_TRAVEL_DELAY");
        assertThat(classifier.classify("ACCEPTED", true, false, 0, 10)).isEqualTo("LOCATION_UPDATE_FAILURE");
    }
    @Test void heartbeatDoesNoWorkWhenThereAreNoStreams() {
        TrackingHub hub = new TrackingHub();
        hub.heartbeat();
        assertThat(hub.hasSubscribers(UUID.randomUUID())).isFalse();
    }
    @Test void missingGeminiUsesTemplateFromOrderFacts() {
        JdbcTemplate jdbc=mock(JdbcTemplate.class);
        TrackingService tracking=mock(TrackingService.class);
        @SuppressWarnings("unchecked") ObjectProvider<org.springframework.ai.chat.client.ChatClient.Builder> clients=mock(ObjectProvider.class);
        UUID customer=UUID.randomUUID(), order=UUID.randomUUID();
        when(jdbc.query(anyString(),any(org.springframework.jdbc.core.RowMapper.class),eq(order),eq(customer)))
                .thenReturn(List.of(new SupportService.Fact("PLACED",null,0)));
        when(tracking.snapshot(order,customer)).thenReturn(new TrackingService.Snapshot(order,"PLACED",null,
                new TrackingService.Location(1,2),new TrackingService.Eta(null,"rider is not assigned")));
        when(clients.getIfAvailable()).thenReturn(null);
        var service=new SupportService(jdbc,tracking,new DelayClassifier(),clients);
        var result=service.ask(customer,order,"Where is my order?");
        assertThat(result.answer()).contains("currently PLACED","ETA is not available yet");
        assertThat(result.delay_reason()).isEqualTo("UNKNOWN");
    }
}
