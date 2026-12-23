package com.tomato.payments;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.Operation;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {
    private static final Pattern SIGNATURE = Pattern.compile("^t=(\\d+),v1=([0-9a-fA-F]{64})$");
    private final PaymentWebhookService payments;
    private final ObjectMapper mapper;
    private final byte[] secret;

    public PaymentWebhookController(PaymentWebhookService payments, ObjectMapper mapper,
                                    @Value("${app.payment.webhook-secret}") String secret) {
        this.payments = payments;
        this.mapper = mapper;
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    public record WebhookRequest(String id, String type, Data data) {
        public record Data(String order_id, Long amount) {}
    }

    @PostMapping(value = "/webhook", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary="Accept a signed payment webhook", description="Send X-Signature as t=<unix seconds>,v1=<hex HMAC-SHA256>. The digest signs the exact raw UTF-8 body with PAYMENT_WEBHOOK_SECRET over the bytes of <t>.<raw-body>. Timestamps outside five minutes, invalid signatures, replayed IDs, amount mismatches, and cancelled orders are rejected.")
    public PaymentWebhookService.AcceptedEvent webhook(@RequestHeader(value = "X-Signature", required = false) String signature,
                                                       @RequestBody byte[] rawBody) {
        verify(signature, rawBody);
        WebhookRequest event;
        try {
            event = mapper.readValue(rawBody, WebhookRequest.class);
        } catch (java.io.IOException ex) {
            throw new ApiException(400, "Payment webhook body is invalid");
        }
        if (event == null || event.data() == null || event.data().order_id() == null || event.data().amount() == null)
            throw new ApiException(400, "Payment webhook fields are required");
        java.util.UUID orderId;
        try {
            orderId = java.util.UUID.fromString(event.data().order_id());
        } catch (IllegalArgumentException ex) {
            throw new ApiException(400, "Payment order_id must be a UUID");
        }
        return payments.accept(event.id(), event.type(), orderId, event.data().amount());
    }

    private void verify(String header, byte[] rawBody) {
        Matcher matcher = header == null ? null : SIGNATURE.matcher(header);
        if (matcher == null || !matcher.matches()) throw new ApiException(401, "Payment signature is invalid");
        long timestamp;
        try {
            timestamp = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException ex) {
            throw new ApiException(401, "Payment signature is invalid");
        }
        long now = Instant.now().getEpochSecond();
        if (timestamp < now - 300 || timestamp > now + 300)
            throw new ApiException(401, "Payment signature timestamp is outside the allowed window");

        byte[] supplied;
        try {
            supplied = HexFormat.of().parseHex(matcher.group(2));
        } catch (IllegalArgumentException ex) {
            throw new ApiException(401, "Payment signature is invalid");
        }
        byte[] expected = sign(timestamp, rawBody);
        if (!MessageDigest.isEqual(expected, supplied)) throw new ApiException(401, "Payment signature is invalid");
    }

    private byte[] sign(long timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", ex);
        }
    }
}
