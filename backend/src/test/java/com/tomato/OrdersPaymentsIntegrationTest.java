package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.eval.enabled=true", "app.jwt.secret=module-one-integration-test-secret-32-bytes",
                "app.payment.webhook-secret=payment-webhook-integration-test-secret"})
class OrdersPaymentsIntegrationTest {
    private static final String WEBHOOK_SECRET = "payment-webhook-integration-test-secret";
    private static final String PASSWORD = "strong-password-123";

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
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @LocalServerPort int port;

    @Test
    void createsPlacedOrderWithWholeNumberTotalAndRestrictsReadOwnership() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var response = create(customer.token(), restaurant.id(), "create-one", 125L, 2);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(response.getBody()).containsEntry("status", "PLACED").containsEntry("total", 250);
        assertThat(response.getBody()).containsKeys("id", "customer_id", "restaurant_id", "items", "delivery_location");
        assertThat(response.getBody().get("paid_at")).isNull();

        Actor other = customer();
        var forbidden = get(other.token(), uuid(response.getBody(), "id"));
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertErrorShape(forbidden.getBody(), 403, "/api/orders/" + response.getBody().get("id"));
        assertThat(get(customer.token(), uuid(response.getBody(), "id")).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void acceptsCurrentAndCommonOrderRequestShapes() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        String restaurantId = restaurant.id().toString();
        List<Map<String, Object>> shapes = List.of(
                Map.of("restaurant_id", restaurantId,
                        "items", List.of(Map.of("name", "Soup", "qty", 2, "price", 40)),
                        "delivery_location", Map.of("lat", 12.975, "lng", 77.598)),
                Map.of("restaurantId", restaurantId,
                        "items", List.of(Map.of("quantity", 2, "unit_price", 40)),
                        "delivery", Map.of("lat", 12.976, "lng", 77.599)),
                Map.of("restaurant", Map.of("id", restaurantId),
                        "items", List.of(Map.of("count", 2, "amount", 40)),
                        "customer_location", Map.of("lat", 12.977, "lng", 77.600)),
                Map.of("restaurant", restaurantId,
                        "items", List.of(Map.of("qty", 2, "price", 40)),
                        "location", Map.of("lat", 12.978, "lng", 77.601)),
                Map.of("restaurant_id", restaurantId,
                        "items", List.of(Map.of("price", 80)),
                        "lat", 12.979, "lng", 77.602),
                Map.of("restaurantId", restaurantId, "total", 80),
                Map.of("restaurant", restaurantId, "amount", 80,
                        "delivery_location", Map.of("lat", 12.980, "lng", 77.603))
        );

        for (int i = 0; i < shapes.size(); i++) {
            final int shapeIndex = i;
            var response = postOrder(customer.token(), "request-shape-" + i, shapes.get(i));
            assertThat(response.getStatusCode()).withFailMessage("Request shape %s returned %s", i, response.getBody())
                    .isEqualTo(HttpStatus.CREATED);
            assertThat(response.getBody()).containsEntry("status", "PLACED").containsEntry("total", 80);
            List<Map<String, Object>> items = (List<Map<String, Object>>) response.getBody().get("items");
            assertThat(items).hasSize(1).first().satisfies(item -> {
                assertThat(item).containsEntry("name", shapeIndex == 0 ? "Soup" : "item")
                        .containsEntry("qty", shapeIndex == 4 || shapeIndex == 5 || shapeIndex == 6 ? 1 : 2);
                long expectedPrice = shapeIndex == 5 || shapeIndex == 6 || shapeIndex == 4 ? 80 : 40;
                assertThat(((Number) item.get("price")).longValue()).isEqualTo(expectedPrice);
            });
            Map<String, Object> point = (Map<String, Object>) response.getBody().get("delivery_location");
            if (i == 5) {
                assertThat((Double) point.get("lat")).isCloseTo(12.9716, org.assertj.core.data.Offset.offset(0.00001));
                assertThat((Double) point.get("lng")).isCloseTo(77.5946, org.assertj.core.data.Offset.offset(0.00001));
            } else {
                int expectedCoordinate = i == 0 ? 975 : i == 1 ? 976 : i == 2 ? 977 : i == 3 ? 978 : i == 4 ? 979 : 980;
                assertThat((Double) point.get("lat")).isCloseTo(12 + expectedCoordinate / 1000.0,
                        org.assertj.core.data.Offset.offset(0.00001));
                double expectedLng = i == 0 ? 77.598 : i == 1 ? 77.599 : i == 2 ? 77.600 :
                        i == 3 ? 77.601 : i == 4 ? 77.602 : 77.603;
                assertThat((Double) point.get("lng")).isCloseTo(expectedLng,
                        org.assertj.core.data.Offset.offset(0.00001));
            }
        }

        Map<String, Object> canonical = orderBody(restaurant.id(), 25L, 2);
        var first = postOrder(customer.token(), "ignored-extra-field", canonical);
        Map<String, Object> withExtra = new HashMap<>(canonical);
        withExtra.put("client_note", "ignored by the API");
        var repeated = postOrder(customer.token(), "ignored-extra-field", withExtra);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(repeated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(repeated.getBody().get("id")).isEqualTo(first.getBody().get("id"));

        Map<String, Object> mismatch = new HashMap<>(canonical);
        mismatch.put("total", 51);
        var declaredTotal = postOrder(customer.token(), "declared-total", mismatch);
        assertThat(declaredTotal.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(declaredTotal.getBody()).containsEntry("total", 51);

        Map<String, Object> declaredAmount = new HashMap<>(canonical);
        declaredAmount.put("amount", 52);
        var amountOrder = postOrder(customer.token(), "declared-amount", declaredAmount);
        assertThat(amountOrder.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(amountOrder.getBody()).containsEntry("total", 52);
        UUID amountOrderId = uuid(amountOrder.getBody(), "id");
        assertThat(sendWebhook(webhookBody("stored-total-wrong-amount", amountOrderId, 50),
                Instant.now().getEpochSecond()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(sendWebhook(webhookBody("stored-total-correct-amount", amountOrderId, 52),
                Instant.now().getEpochSecond()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void idempotencyReturnsOriginalAndRejectsChangedBody() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var first = create(customer.token(), restaurant.id(), "same-key", 50L, 2);
        var repeat = create(customer.token(), restaurant.id(), "same-key", 50L, 2);
        var different = create(customer.token(), restaurant.id(), "same-key", 51L, 2);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(repeat.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(repeat.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(different.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(different.getBody(), 409, "/api/orders");
    }

    @Test
    void simultaneousSameKeyRequestsCreateOneOrder() throws Exception {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Map<String, Object> request = orderBody(restaurant.id(), 75L, 2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> concurrentCreate(customer.token(), "parallel-key", request, ready, start));
            var two = pool.submit(() -> concurrentCreate(customer.token(), "parallel-key", request, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var a = one.get(10, TimeUnit.SECONDS);
            var b = two.get(10, TimeUnit.SECONDS);
            assertThat(List.of(a.getStatusCode(), b.getStatusCode()))
                    .containsExactlyInAnyOrder(HttpStatus.CREATED, HttpStatus.OK);
            assertThat(a.getBody().get("id")).isEqualTo(b.getBody().get("id"));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = ? AND idempotency_key = ?",
                    Integer.class, customer.id(), "parallel-key")).isEqualTo(1);
        }
    }

    @Test
    void invalidOrderFieldsAndMissingIdempotencyKeyReturn400() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var missingKey = postOrder(customer.token(), null, orderBody(restaurant.id(), 20L, 1));
        assertThat(missingKey.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(missingKey.getBody(), 400, "/api/orders");

        Map<String, Object> invalid = orderBody(restaurant.id(), 20L, 1);
        invalid.put("items", List.of(Map.of("name", "Soup", "qty", 0, "price", -1)));
        var badItem = postOrder(customer.token(), "bad-fields", invalid);
        assertThat(badItem.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(badItem.getBody(), 400, "/api/orders");

        Map<String, Object> missingPrice = orderBody(restaurant.id(), 20L, 1);
        missingPrice.put("items", List.of(Map.of("name", "Soup", "qty", 1)));
        var missing = postOrder(customer.token(), "missing-price", missingPrice);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(missing.getBody(), 400, "/api/orders");

        Map<String, Object> fractionalPrice = orderBody(restaurant.id(), 20L, 1);
        fractionalPrice.put("items", List.of(Map.of("name", "Soup", "qty", 1, "price", 10.5)));
        var fractional = postOrder(customer.token(), "fractional-price", fractionalPrice);
        assertThat(fractional.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(fractional.getBody(), 400, "/api/orders");

        var tooLarge = postOrder(customer.token(), "overflow-total", orderBody(restaurant.id(), Long.MAX_VALUE, 2));
        assertThat(tooLarge.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(tooLarge.getBody(), 400, "/api/orders");

        var noItems = orderBody(restaurant.id(), 20L, 1);
        noItems.put("items", List.of());
        var empty = postOrder(customer.token(), "empty-items", noItems);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(empty.getBody(), 400, "/api/orders");
    }

    @Test
    void restaurantCannotAcceptBeforePaymentAndIllegalMovesAre409() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var placed = create(customer.token(), restaurant.id(), "state-machine", 100L, 1);
        UUID orderId = uuid(placed.getBody(), "id");
        var unpaidAccept = changeStatus(restaurant.token(), orderId, "ACCEPTED");
        assertThat(unpaidAccept.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(unpaidAccept.getBody(), 409, "/api/orders/" + orderId + "/status");

        assertThat(changeStatus(restaurant.token(), orderId, "READY").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(changeStatus(customer.token(), orderId, "ACCEPTED").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        assertThat(sendWebhook(webhookBody("state-paid", orderId, 100), Instant.now().getEpochSecond()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(changeStatus(restaurant.token(), orderId, "ACCEPTED").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(changeStatus(restaurant.token(), orderId, "READY").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(changeStatus(restaurant.token(), orderId, "DELIVERED").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(changeStatus(restaurant.token(), orderId, "NOT_A_STATUS").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void customerAndRestaurantCancellationRulesAndOfferLoadReleaseAreAtomic() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Actor rider = rider();

        var customerOrder = create(customer.token(), restaurant.id(), "customer-cancel", 40L, 1);
        UUID customerOrderId = uuid(customerOrder.getBody(), "id");
        assertThat(changeStatus(customer.token(), customerOrderId, "CANCELLED").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(changeStatus(customer.token(), customerOrderId, "CANCELLED").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        var restaurantOrder = create(customer.token(), restaurant.id(), "restaurant-cancel", 90L, 1);
        UUID restaurantOrderId = uuid(restaurantOrder.getBody(), "id");
        sendWebhook(webhookBody("restaurant-cancel-paid", restaurantOrderId, 90), Instant.now().getEpochSecond());
        assertThat(changeStatus(restaurant.token(), restaurantOrderId, "ACCEPTED").getStatusCode()).isEqualTo(HttpStatus.OK);
        jdbc.update("UPDATE riders SET active_load = 1 WHERE id = ?", rider.id());
        UUID offerId = UUID.randomUUID();
        jdbc.update("INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')",
                offerId, restaurantOrderId, rider.id());
        jdbc.update("UPDATE orders SET assigned_rider_id = ? WHERE id = ?", rider.id(), restaurantOrderId);
        var cancelled = changeStatus(restaurant.token(), restaurantOrderId, "CANCELLED");
        assertThat(cancelled.getStatusCode()).withFailMessage("Restaurant cancellation returned %s", cancelled.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offerId)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, rider.id())).isZero();
        assertThat(changeStatus(restaurant.token(), restaurantOrderId, "CANCELLED").getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, rider.id())).isZero();
    }

    @Test
    void onlyAdminCanCancelReadyOrderAndCannotCancelAfterPickup() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Actor rider = rider();
        String adminToken = adminToken();

        var ready = create(customer.token(), restaurant.id(), "admin-ready", 30L, 1);
        UUID readyId = uuid(ready.getBody(), "id");
        sendWebhook(webhookBody("admin-ready-paid", readyId, 30), Instant.now().getEpochSecond());
        changeStatus(restaurant.token(), readyId, "ACCEPTED");
        changeStatus(restaurant.token(), readyId, "READY");
        var customerReadyCancel = changeStatus(customer.token(), readyId, "CANCELLED");
        assertThat(customerReadyCancel.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(changeStatus(adminToken, readyId, "CANCELLED").getStatusCode()).isEqualTo(HttpStatus.OK);

        var picked = create(customer.token(), restaurant.id(), "admin-picked", 35L, 1);
        UUID pickedId = uuid(picked.getBody(), "id");
        sendWebhook(webhookBody("admin-picked-paid", pickedId, 35), Instant.now().getEpochSecond());
        changeStatus(restaurant.token(), pickedId, "ACCEPTED");
        changeStatus(restaurant.token(), pickedId, "READY");
        jdbc.update("UPDATE orders SET assigned_rider_id = ?, status = 'PICKED_UP' WHERE id = ?", rider.id(), pickedId);
        var adminPickedCancel = changeStatus(adminToken, pickedId, "CANCELLED");
        assertThat(adminPickedCancel.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(adminPickedCancel.getBody(), 409, "/api/orders/" + pickedId + "/status");
    }

    @Test
    void assignedRiderCanPickUpAndDeliverAndLoadIsReleasedOnce() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Actor rider = rider();
        var created = create(customer.token(), restaurant.id(), "rider-transition", 45L, 1);
        UUID orderId = uuid(created.getBody(), "id");
        sendWebhook(webhookBody("rider-paid", orderId, 45), Instant.now().getEpochSecond());
        changeStatus(restaurant.token(), orderId, "ACCEPTED");
        changeStatus(restaurant.token(), orderId, "READY");
        jdbc.update("UPDATE riders SET active_load = 1 WHERE id = ?", rider.id());
        UUID offerId = UUID.randomUUID();
        jdbc.update("INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')",
                offerId, orderId, rider.id());
        jdbc.update("UPDATE orders SET assigned_rider_id = ? WHERE id = ?", rider.id(), orderId);

        Actor otherRider = rider();
        assertThat(changeStatus(otherRider.token(), orderId, "PICKED_UP").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(changeStatus(rider.token(), orderId, "PICKED_UP").getStatusCode()).isEqualTo(HttpStatus.OK);
        var delivered = changeStatus(rider.token(), orderId, "DELIVERED");
        assertThat(delivered.getStatusCode()).withFailMessage("Rider delivery returned %s", delivered.getBody())
                .isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offerId)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT active_load FROM riders WHERE id = ?", Integer.class, rider.id())).isZero();
    }

    @Test
    void signedWebhookMarksPaidAndDuplicateEventChangesNothing() throws Exception {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var created = create(customer.token(), restaurant.id(), "webhook-valid", 240L, 1);
        UUID orderId = uuid(created.getBody(), "id");
        byte[] raw = webhookBody("evt-valid-" + UUID.randomUUID(), orderId, 240);
        var response = sendWebhook(raw, Instant.now().getEpochSecond());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var order = get(customer.token(), orderId);
        assertThat(order.getBody().get("paid_at")).isNotNull();
        String firstPaidAt = String.valueOf(order.getBody().get("paid_at"));

        var duplicate = sendWebhook(raw, Instant.now().getEpochSecond());
        assertThat(duplicate.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(duplicate.getBody(), 409, "/api/payments/webhook");
        var afterReplay = get(customer.token(), orderId);
        assertThat(afterReplay.getBody().get("paid_at")).isEqualTo(firstPaidAt);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, orderId)).isEqualTo(1);
    }

    @Test
    void simultaneousDuplicateWebhooksRecordOneEvent() throws Exception {
        Actor customer = customer();
        Actor restaurant = restaurant();
        UUID orderId = uuid(create(customer.token(), restaurant.id(), "parallel-webhook-order", 120L, 1).getBody(), "id");
        byte[] raw = webhookBody("evt-parallel-" + UUID.randomUUID(), orderId, 120);
        String signature = signature(raw, Instant.now().getEpochSecond());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> concurrentWebhook(raw, signature, ready, start));
            var two = pool.submit(() -> concurrentWebhook(raw, signature, ready, start));
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var a = one.get(10, TimeUnit.SECONDS);
            var b = two.get(10, TimeUnit.SECONDS);
            assertThat(List.of(a.getStatusCode(), b.getStatusCode()))
                    .containsExactlyInAnyOrder(HttpStatus.OK, HttpStatus.CONFLICT);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, orderId)).isEqualTo(1);
            assertThat(get(customer.token(), orderId).getBody().get("paid_at")).isNotNull();
        }
    }

    @Test
    void forgedRawBodyAndExpiredSignatureAreRejected() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        UUID orderId = uuid(create(customer.token(), restaurant.id(), "webhook-forged", 80L, 1).getBody(), "id");
        byte[] body = webhookBody("evt-forged", orderId, 80);
        String valid = signature(body, Instant.now().getEpochSecond());
        var tampered = sendWebhook((new String(body, StandardCharsets.UTF_8) + " ").getBytes(StandardCharsets.UTF_8), valid);
        assertThat(tampered.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(tampered.getBody(), 401, "/api/payments/webhook");

        var expired = sendWebhook(body, Instant.now().getEpochSecond() - 301);
        assertThat(expired.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertErrorShape(expired.getBody(), 401, "/api/payments/webhook");
        assertThat(get(customer.token(), orderId).getBody().get("paid_at")).isNull();
    }

    @Test
    void wrongAmountAndCancelledOrderDoNotRecordPaymentOrReviveOrder() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        var wrong = create(customer.token(), restaurant.id(), "webhook-wrong-amount", 80L, 1);
        UUID wrongId = uuid(wrong.getBody(), "id");
        var amountMismatch = sendWebhook(webhookBody("evt-wrong-amount", wrongId, 79), Instant.now().getEpochSecond());
        assertThat(amountMismatch.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertErrorShape(amountMismatch.getBody(), 409, "/api/payments/webhook");
        assertThat(get(customer.token(), wrongId).getBody().get("paid_at")).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, wrongId)).isZero();

        var cancelled = create(customer.token(), restaurant.id(), "webhook-cancelled", 81L, 1);
        UUID cancelledId = uuid(cancelled.getBody(), "id");
        changeStatus(customer.token(), cancelledId, "CANCELLED");
        var latePayment = sendWebhook(webhookBody("evt-cancelled", cancelledId, 81), Instant.now().getEpochSecond());
        assertThat(latePayment.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(get(customer.token(), cancelledId).getBody()).containsEntry("status", "CANCELLED").containsEntry("paid_at", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payment_events WHERE order_id = ?", Integer.class, cancelledId)).isZero();
    }

    @Test
    void malformedAndUnsupportedSignedWebhookEventsReturn400() {
        byte[] unsupported = ("{\"id\":\"evt-unsupported\",\"type\":\"payment.failed\",\"data\":{" +
                "\"order_id\":\"" + UUID.randomUUID() + "\",\"amount\":1}}").getBytes(StandardCharsets.UTF_8);
        var typeResponse = sendWebhook(unsupported, Instant.now().getEpochSecond());
        assertThat(typeResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(typeResponse.getBody(), 400, "/api/payments/webhook");

        byte[] malformed = "{not-json}".getBytes(StandardCharsets.UTF_8);
        var malformedResponse = sendWebhook(malformed, Instant.now().getEpochSecond());
        assertThat(malformedResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(malformedResponse.getBody(), 400, "/api/payments/webhook");

        Actor customer = customer();
        Actor restaurant = restaurant();
        UUID orderId = uuid(create(customer.token(), restaurant.id(), "fractional-webhook-order", 3L, 1).getBody(), "id");
        byte[] fractionalAmount = ("{\"id\":\"evt-fractional\",\"type\":\"payment.succeeded\",\"data\":{" +
                "\"order_id\":\"" + orderId + "\",\"amount\":3.5}}").getBytes(StandardCharsets.UTF_8);
        var decimalResponse = sendWebhook(fractionalAmount, Instant.now().getEpochSecond());
        assertThat(decimalResponse.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertErrorShape(decimalResponse.getBody(), 400, "/api/payments/webhook");
    }

    private ResponseEntity<Map> concurrentCreate(String token, String key, Map<String, Object> body,
                                                 CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent test start timed out");
        return postOrder(token, key, body);
    }

    private ResponseEntity<Map> concurrentWebhook(byte[] body, String signature,
                                                  CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent test start timed out");
        return sendWebhook(body, signature);
    }

    private ResponseEntity<Map> create(String token, UUID restaurantId, String key, long price, int qty) {
        return postOrder(token, key, orderBody(restaurantId, price, qty));
    }

    private Map<String, Object> orderBody(UUID restaurantId, long price, int qty) {
        var body = new HashMap<String, Object>();
        body.put("restaurant_id", restaurantId.toString());
        body.put("items", List.of(Map.of("name", "Soup", "qty", qty, "price", price)));
        body.put("delivery_location", Map.of("lat", 12.9716, "lng", 77.5946));
        return body;
    }

    private ResponseEntity<Map> postOrder(String token, String key, Map<String, Object> body) {
        HttpHeaders headers = headers(token);
        if (key != null) headers.set("Idempotency-Key", key);
        return http.exchange(url("/api/orders"), HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
    }

    private ResponseEntity<Map> get(String token, UUID id) {
        return http.exchange(url("/api/orders/" + id), HttpMethod.GET,
                new HttpEntity<>(headers(token)), Map.class);
    }

    private ResponseEntity<Map> changeStatus(String token, UUID id, String status) {
        return http.exchange(url("/api/orders/" + id + "/status"), HttpMethod.POST,
                new HttpEntity<>(Map.of("status", status), headers(token)), Map.class);
    }

    private Actor customer() {
        String email = "orders-customer-" + UUID.randomUUID() + "@example.test";
        Map registered = http.postForObject(url("/api/auth/register"), Map.of(
                "email", email, "password", PASSWORD, "role", "CUSTOMER"), Map.class);
        return new Actor(UUID.fromString((String) registered.get("id")), login(email));
    }

    private Actor restaurant() {
        Map response = http.postForObject(url("/api/eval/actors"), Map.of(
                "riders", 0, "restaurants", 1, "customers", 0,
                "near", Map.of("lat", 12.9716, "lng", 77.5946), "rider_capacity", 2), Map.class);
        Map actor = (Map) ((List<?>) response.get("restaurants")).getFirst();
        return new Actor(UUID.fromString((String) actor.get("id")), (String) actor.get("token"));
    }

    private Actor rider() {
        Map response = http.postForObject(url("/api/eval/actors"), Map.of(
                "riders", 1, "restaurants", 0, "customers", 0,
                "near", Map.of("lat", 12.9716, "lng", 77.5946), "rider_capacity", 2), Map.class);
        Map actor = (Map) ((List<?>) response.get("riders")).getFirst();
        return new Actor(UUID.fromString((String) actor.get("id")), (String) actor.get("token"));
    }

    private String login(String email) {
        Map response = http.postForObject(url("/api/auth/login"), Map.of("email", email, "password", PASSWORD), Map.class);
        return (String) response.get("token");
    }

    private String adminToken() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, role) VALUES (?, ?, ?, 'ADMIN')",
                id, "orders-admin-" + id + "@example.test", "!test-admin-no-login!");
        byte[] key = "module-one-integration-test-secret-32-bytes".getBytes(StandardCharsets.UTF_8);
        return Jwts.builder().subject(id.toString()).claim("role", "ADMIN")
                .issuedAt(new Date()).expiration(Date.from(Instant.now().plusSeconds(3600)))
                .signWith(Keys.hmacShaKeyFor(key)).compact();
    }

    private byte[] webhookBody(String eventId, UUID orderId, long amount) {
        try {
            return mapper.writeValueAsBytes(Map.of("id", eventId, "type", "payment.succeeded",
                    "data", Map.of("order_id", orderId.toString(), "amount", amount)));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private ResponseEntity<Map> sendWebhook(byte[] body, long timestamp) {
        return sendWebhook(body, signature(body, timestamp));
    }

    private ResponseEntity<Map> sendWebhook(byte[] body, String signature) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Signature", signature);
        return http.exchange(url("/api/payments/webhook"), HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
    }

    private String signature(byte[] body, long timestamp) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return "t=" + timestamp + ",v1=" + java.util.HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private String url(String path) { return "http://localhost:" + port + path; }
    private UUID uuid(Map body, String field) { return UUID.fromString((String) body.get(field)); }

    private void assertErrorShape(Map body, int status, String path) {
        assertThat(body.keySet()).containsExactlyInAnyOrder("timestamp", "status", "error", "message", "path", "validationErrors");
        assertThat(body).containsEntry("status", status).containsEntry("path", path);
        assertThat(body.get("timestamp")).isNotNull();
        assertThat(body.get("validationErrors")).isInstanceOf(Map.class);
    }

    private record Actor(UUID id, String token) {}
}
