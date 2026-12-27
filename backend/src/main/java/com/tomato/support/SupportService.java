package com.tomato.support;

import com.tomato.common.ApiException;
import com.tomato.tracking.TrackingService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class SupportService {
    private static final ExecutorService MODEL_CALLS = Executors.newVirtualThreadPerTaskExecutor();

    private final JdbcTemplate jdbc;
    private final TrackingService tracking;
    private final DelayClassifier classifier;
    private final ModelCall modelCall;
    private final long timeoutSeconds;

    @Autowired
    public SupportService(JdbcTemplate jdbc, TrackingService tracking, DelayClassifier classifier,
                          ObjectProvider<ChatClient.Builder> clients,
                          @Value("${app.support.model-timeout-seconds:8}") long timeoutSeconds) {
        this(jdbc, tracking, classifier, (question, tools) -> {
            ChatClient.Builder builder = clients.getIfAvailable();
            if (builder == null) throw new IllegalStateException("Gemini chat client is unavailable");
            String answer = builder.build().prompt()
                    .system("Answer using the provided order tools only. Do not invent order facts.")
                    .user(question).tools(tools).call().content();
            if (answer == null || answer.isBlank()) throw new IllegalStateException("Gemini returned an empty answer");
            return answer;
        }, timeoutSeconds);
    }

    public SupportService(JdbcTemplate jdbc, TrackingService tracking, DelayClassifier classifier,
                          ObjectProvider<ChatClient.Builder> clients) {
        this(jdbc, tracking, classifier, clients, 8);
    }

    SupportService(JdbcTemplate jdbc, TrackingService tracking, DelayClassifier classifier,
                   ModelCall modelCall, long timeoutSeconds) {
        this.jdbc = jdbc;
        this.tracking = tracking;
        this.classifier = classifier;
        this.modelCall = modelCall;
        this.timeoutSeconds = Math.max(0, timeoutSeconds);
    }

    public SupportController.AskResponse ask(UUID customer, UUID orderId, String question) {
        List<Fact> rows = jdbc.query("SELECT status,assigned_rider_id,dispatch_attempt FROM orders WHERE id=? AND customer_id=?",
                (rs, n) -> new Fact(rs.getString(1), rs.getObject(2, UUID.class), rs.getInt(3)), orderId, customer);
        if (rows.isEmpty()) throw new ApiException(404, "Order was not found");
        Fact fact = rows.getFirst();
        var eta = tracking.snapshot(orderId, customer).eta();
        boolean located = fact.rider() != null && eta.minutes() != null;
        String reason = classifier.classify(fact.status(), fact.rider() != null, located, fact.attempt(), eta.minutes());
        var tools = new SupportTools(orderId, customer, jdbc, tracking, reason);
        String answer = requestAnswer(question, tools, fact.status(), reason, eta.minutes());
        return new SupportController.AskResponse(answer, fact.status(), reason, eta.minutes());
    }

    private String requestAnswer(String question, SupportTools tools, String status, String reason, Integer eta) {
        Future<String> pending = MODEL_CALLS.submit(() -> modelCall.answer(question, tools));
        try {
            String answer = pending.get(timeoutSeconds, TimeUnit.SECONDS);
            return answer == null || answer.isBlank() ? template(status, reason, eta) : answer;
        } catch (TimeoutException ex) {
            pending.cancel(true);
            return template(status, reason, eta);
        } catch (ExecutionException ex) {
            return template(status, reason, eta);
        } catch (InterruptedException ex) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            return template(status, reason, eta);
        }
    }

    private String template(String status, String reason, Integer eta) {
        return "Your order is currently " + status + ". " +
                (eta == null ? "An ETA is not available yet." : "The estimated time is about " + eta + " minutes.") +
                " Delay classification: " + reason.replace('_', ' ').toLowerCase() + ".";
    }

    @FunctionalInterface
    interface ModelCall {
        String answer(String question, SupportTools tools) throws Exception;
    }

    public record Fact(String status, UUID rider, int attempt) {}
}
