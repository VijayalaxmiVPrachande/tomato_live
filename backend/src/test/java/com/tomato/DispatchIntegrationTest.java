package com.tomato;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.dispatch.DispatchMessages.DispatchOrder;
import com.tomato.dispatch.DispatchRabbitConfig;
import com.tomato.dispatch.DispatchService;
import com.tomato.dispatch.DispatchWakeup;
import com.tomato.riders.RiderLocationService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.LinkedBlockingQueue;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.eval.enabled=true", "app.jwt.secret=module-one-integration-test-secret-32-bytes",
                "app.payment.webhook-secret=payment-webhook-integration-test-secret"})
class DispatchIntegrationTest {
    private static final String WEBHOOK_SECRET = "payment-webhook-integration-test-secret";
    private static final String PASSWORD = "strong-password-123";
    private static final double LAT = 12.9716;
    private static final double LNG = 77.5946;

    @Container static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("postgis/postgis:16-3.4").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("tomato_dispatch_test").withUsername("tomato").withPassword("tomato");
    @Container static final GenericContainer<?> redis = new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
    @Container static final GenericContainer<?> rabbit = new GenericContainer<>("rabbitmq:4-management-alpine")
            .withEnv("RABBITMQ_DEFAULT_USER", "tomato")
            .withEnv("RABBITMQ_DEFAULT_PASS", "tomato")
            .withExposedPorts(5672, 15672);

    @DynamicPropertySource static void dependencies(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", redis::getFirstMappedPort);
        registry.add("spring.rabbitmq.host", rabbit::getHost);
        registry.add("spring.rabbitmq.port", rabbit::getFirstMappedPort);
        registry.add("spring.rabbitmq.username", () -> "tomato");
        registry.add("spring.rabbitmq.password", () -> "tomato");
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired DispatchService dispatch;
    @Autowired DispatchWakeup dispatchWakeup;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired RabbitTemplate rabbitTemplate;
    @Autowired RabbitAdmin rabbitAdmin;
    @Autowired RabbitListenerEndpointRegistry listenerRegistry;
    @Autowired ObjectMapper mapper;
    @LocalServerPort int port;

    @BeforeEach
    void clearDispatchState() {
        listenerRegistry.stop();
        jdbc.execute("TRUNCATE payment_events, dispatch_outbox, order_status_history, order_items, offers, " +
                "orders, restaurants, riders, users RESTART IDENTITY CASCADE");
        List.of(DispatchRabbitConfig.READY, DispatchRabbitConfig.TIMEOUT, DispatchRabbitConfig.DLQ,
                DispatchRabbitConfig.DELAY_5, DispatchRabbitConfig.DELAY_10, DispatchRabbitConfig.DELAY_20,
                DispatchRabbitConfig.DELAY_30, DispatchRabbitConfig.TIMEOUT_DELAY)
                .forEach(queue -> rabbitAdmin.purgeQueue(queue));
        redisTemplate.delete(List.of(RiderLocationService.POSITIONS, RiderLocationService.LAST_SEEN,
                DispatchWakeup.STOPPED_ORDERS, "dispatch:stopped-wake-lock"));
        listenerRegistry.start();
    }

    @Test
    void twoParallelWorkersForOneOrderCreateOneOfferAndReserveOneSlot() throws Exception {
        Actor rider = rider(2);
        ping(rider, LAT, LNG);
        UUID orderId = readyOrder();
        runTwoWorkers(orderId, 0);
        awaitOfferCount(orderId, 1);
        assertThat(offers(orderId)).isEqualTo(1);
        assertThat(load(rider.id())).isEqualTo(1);
    }

    @Test
    void dispatchStatusIsPublicAndContainsOnlyAggregateFields() {
        var response = http.getForEntity(url("/api/dispatch/status"), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("ready_waiting", "riders_online", "surge_level",
                "surge_enabled", "batching_enabled", "batched_assignments", "rate_limit_per_minute");
        assertThat(response.getBody()).containsEntry("surge_enabled", true).containsEntry("batching_enabled", true)
                .containsEntry("rate_limit_per_minute", 120);
    }

    @Test
    void manyParallelDispatchesWithSurgeAndBatchingKeepAssignmentAndCapacityInvariants() throws Exception {
        assertThat(dispatch.surgeEnabled()).isTrue();
        assertThat(dispatch.batchingEnabled()).isTrue();
        Actor restaurant = restaurant();
        List<Actor> riders = List.of(rider(2), rider(2), rider(2), rider(2), rider(2));
        riders.forEach(rider -> ping(rider, LAT, LNG));
        List<UUID> orders = new java.util.ArrayList<>();
        for (int i = 0; i < 10; i++) orders.add(readyOrder(customer(), restaurant));
        jdbc.update("UPDATE orders SET dispatch_attempt=0 WHERE id IN (" +
                String.join(",", java.util.Collections.nCopies(orders.size(), "?")) + ")", orders.toArray());

        CountDownLatch ready = new CountDownLatch(orders.size());
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(orders.size())) {
            List<java.util.concurrent.Future<?>> calls = new java.util.ArrayList<>();
            for (UUID orderId : orders) {
                calls.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Dispatch start timed out");
                    dispatch.process(orderId, 0);
                    return null;
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (var call : calls) call.get(20, TimeUnit.SECONDS);
        }
        Awaitility.await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id IN (" +
                        String.join(",", java.util.Collections.nCopies(orders.size(), "?")) + ") " +
                        "AND status IN ('PENDING','ACCEPTED')", Integer.class, orders.toArray())).isEqualTo(10));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM (SELECT order_id FROM offers " +
                "WHERE status IN ('PENDING','ACCEPTED') AND order_id IN (" +
                String.join(",", java.util.Collections.nCopies(orders.size(), "?")) + ") GROUP BY order_id " +
                "HAVING count(*)>1) q", Integer.class, orders.toArray())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM riders WHERE active_load>capacity", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE status='ACCEPTED' AND updated_at>expires_at " +
                "AND order_id IN (" + String.join(",", java.util.Collections.nCopies(orders.size(), "?")) + ")",
                Integer.class, orders.toArray())).isZero();
    }

    @Test
    void batchingPrefersSameRestaurantRiderWhenTheyHaveFreeCapacity() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Actor batchRider = rider(2);
        Actor nearerRider = rider(2);
        ping(batchRider, LAT + 0.01, LNG);
        UUID firstOrder = readyOrder(customer, restaurant);
        awaitOfferCount(firstOrder, 1);
        UUID firstOffer = pendingOfferId(firstOrder);
        assertThat(pendingOfferRider(firstOrder)).isEqualTo(batchRider.id());
        assertThat(accept(batchRider, firstOffer).getStatusCode()).isEqualTo(HttpStatus.OK);

        ping(nearerRider, LAT, LNG);
        UUID secondOrder = readyOrder(customer, restaurant);
        awaitOfferCount(secondOrder, 1);
        assertThat(pendingOfferRider(secondOrder)).isEqualTo(batchRider.id());
        UUID secondOffer = pendingOfferId(secondOrder);
        assertThat(accept(batchRider, secondOffer).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map assigned = http.exchange(url("/api/orders/" + secondOrder), HttpMethod.GET,
                new HttpEntity<>(headers(customer.token())), Map.class).getBody();
        assertThat(assigned).containsEntry("assigned_rider_id", batchRider.id().toString())
                .containsEntry("batch_id", firstOrder.toString());
    }

    @Test
    void batchingFallsBackWhenSameRestaurantRiderHasNoCapacity() {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Actor fullBatchRider = rider(1);
        Actor availableRider = rider(2);
        ping(fullBatchRider, LAT + 0.01, LNG);
        UUID firstOrder = readyOrder(customer, restaurant);
        awaitOfferCount(firstOrder, 1);
        assertThat(accept(fullBatchRider, pendingOfferId(firstOrder)).getStatusCode()).isEqualTo(HttpStatus.OK);

        ping(availableRider, LAT, LNG);
        UUID secondOrder = readyOrder(customer, restaurant);
        awaitOfferCount(secondOrder, 1);
        assertThat(pendingOfferRider(secondOrder)).isEqualTo(availableRider.id());
        assertThat(accept(availableRider, pendingOfferId(secondOrder)).getStatusCode()).isEqualTo(HttpStatus.OK);
        Map assigned = http.exchange(url("/api/orders/" + secondOrder), HttpMethod.GET,
                new HttpEntity<>(headers(customer.token())), Map.class).getBody();
        assertThat(assigned).containsEntry("assigned_rider_id", availableRider.id().toString()).containsEntry("batch_id", null);
    }

    @Test
    void surgeUsesWidestRadiusWhenWaitingOrderRatioExceedsThreshold() {
        assertThat(dispatch.surgeEnabled()).isTrue();
        Actor restaurant = restaurant();
        UUID oldest = readyOrder(customer(), restaurant);
        UUID next = readyOrder(customer(), restaurant);
        Actor distantRider = rider(2);
        ping(distantRider, LAT + 0.055, LNG);
        jdbc.update("UPDATE orders SET dispatch_attempt=0 WHERE id IN (?,?)", oldest, next);
        assertThat(dispatch.dispatchMetrics().surgeLevel()).isGreaterThan(1.0);

        dispatch.process(oldest, 0);

        awaitOfferCount(oldest, 1);
        assertThat(pendingOfferRider(oldest)).isEqualTo(distantRider.id());
    }

    @Test
    void manyOrdersNeverReserveMoreSlotsThanOneRidersCapacity() {
        Actor rider = rider(2);
        ping(rider, LAT, LNG);
        var orders = new java.util.ArrayList<UUID>();
        for (int i = 0; i < 6; i++) orders.add(readyOrder());
        Awaitility.await().atMost(8, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(load(rider.id())).isLessThanOrEqualTo(2));
        assertThat(load(rider.id())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE rider_id=? AND status IN ('PENDING','ACCEPTED')",
                Integer.class, rider.id())).isEqualTo(2);
        assertThat(orders).hasSize(6);
    }

    @Test
    void lateAcceptReturns409AndReleasesExpiredReservationOnce() {
        Actor rider = rider(1);
        UUID orderId = readyOrder();
        UUID offerId = expiredOffer(rider.id(), orderId);
        var response = accept(rider, offerId);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offerId)).isEqualTo("EXPIRED");
        assertThat(load(rider.id())).isZero();
    }

    @Test
    void acceptedOfferAssignsRiderAndKeepsOrderReadyUntilPickup() {
        Actor rider = rider(1);
        UUID orderId = readyOrder();
        UUID offerId = pendingOffer(rider.id(), orderId);
        var accepted = accept(rider, offerId);
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(accepted.getBody()).containsEntry("offer_id", offerId.toString())
                .containsEntry("order_id", orderId.toString()).containsEntry("status", "ACCEPTED");
        assertThat(jdbc.queryForMap("SELECT status,assigned_rider_id FROM orders WHERE id=?", orderId))
                .containsEntry("status", "READY").containsEntry("assigned_rider_id", rider.id());
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offerId)).isEqualTo("ACCEPTED");
        assertThat(load(rider.id())).isEqualTo(1);
    }

    @Test
    void rejectingOfferReleasesSlotAndQueuesAnotherDispatchAttempt() {
        Actor rider=rider(1); UUID orderId=readyOrder(); UUID offerId=pendingOffer(rider.id(),orderId);
        var rejected=http.exchange(url("/api/riders/"+rider.id()+"/offers/"+offerId+"/reject"),HttpMethod.POST,
                new HttpEntity<>(headers(rider.token())),Map.class);
        assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rejected.getBody()).containsEntry("status","REJECTED");
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?",String.class,offerId)).isEqualTo("REJECTED");
        assertThat(load(rider.id())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispatch_outbox WHERE order_id=? AND event_type='DISPATCH_ORDER'",
                Integer.class,orderId)).isGreaterThanOrEqualTo(2);
    }

    @Test
    void customerSseReceivesSnapshotStatusAssignmentLocationAndEtaAndRejectsOtherCustomer() throws Exception {
        Actor customer=customer(); Actor restaurant=restaurant(); Actor rider=rider(2); Actor other=customer();
        ping(rider,LAT,LNG);
        HttpHeaders orderHeaders=headers(customer.token()); orderHeaders.set("Idempotency-Key",UUID.randomUUID().toString());
        Map created=http.postForObject(url("/api/orders"),new HttpEntity<>(Map.of("restaurant_id",restaurant.id().toString(),
                "items",List.of(Map.of("name","Tracking meal","qty",1,"price",100)),
                "delivery_location",Map.of("lat",12.98,"lng",77.61)),orderHeaders),Map.class);
        UUID orderId=UUID.fromString((String)created.get("id"));
        HttpRequest streamRequest=HttpRequest.newBuilder(URI.create(url("/api/orders/"+orderId+"/track")))
                .header("Authorization","Bearer "+customer.token()).header("Accept","text/event-stream").GET().build();
        HttpResponse<java.io.InputStream> stream=HttpClient.newHttpClient().send(streamRequest,HttpResponse.BodyHandlers.ofInputStream());
        assertThat(stream.statusCode()).isEqualTo(200);
        var forbidden=http.exchange(url("/api/orders/"+orderId+"/track"),HttpMethod.GET,
                new HttpEntity<>(headers(other.token())),String.class);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var received=new LinkedBlockingQueue<String>();
        var reader=Executors.newSingleThreadExecutor();
        var read=reader.submit(()->{try(var input=new BufferedReader(new InputStreamReader(stream.body(),StandardCharsets.UTF_8))){String line;while((line=input.readLine())!=null)received.add(line);}catch(java.io.IOException ignored){}});
        try {
            Awaitility.await().atMost(5,TimeUnit.SECONDS).untilAsserted(()->assertThat(received).contains("event:snapshot"));
            byte[] webhook=mapper.writeValueAsBytes(Map.of("id","evt-track-"+UUID.randomUUID(),"type","payment.succeeded",
                    "data",Map.of("order_id",orderId.toString(),"amount",100)));
            HttpHeaders paymentHeaders=new HttpHeaders();paymentHeaders.setContentType(MediaType.APPLICATION_JSON);
            paymentHeaders.set("X-Signature",signature(webhook,Instant.now().getEpochSecond()));
            http.exchange(url("/api/payments/webhook"),HttpMethod.POST,new HttpEntity<>(webhook,paymentHeaders),Map.class);
            changeStatus(restaurant.token(),orderId,"ACCEPTED"); changeStatus(restaurant.token(),orderId,"READY");
            awaitOfferCount(orderId,1);
            UUID offerId=jdbc.queryForObject("SELECT id FROM offers WHERE order_id=? AND status='PENDING'",UUID.class,orderId);
            assertThat(accept(rider,offerId).getStatusCode()).isEqualTo(HttpStatus.OK);
            ping(rider,12.976,77.608);
            changeStatus(rider.token(),orderId,"PICKED_UP");
            Awaitility.await().atMost(8,TimeUnit.SECONDS).untilAsserted(()->{
                List<String> events=List.copyOf(received);
                assertThat(events).contains("event:snapshot","event:status","event:assignment","event:location","event:eta");
                assertThat(String.join("\\n",events)).contains("PICKED_UP",rider.id().toString(),"12.976");
            });
        } finally { try{stream.body().close();}catch(java.io.IOException ignored){};read.cancel(true);reader.shutdownNow(); }
    }

    @Test
    void rabbitTimeoutExpiresPendingOfferAndReleasesItsReservation() {
        Actor rider = rider(1);
        UUID orderId = readyOrder();
        UUID offerId = pendingOffer(rider.id(), orderId);
        jdbc.update("UPDATE offers SET expires_at=now()-interval '1 second' WHERE id=?", offerId);
        rabbitTemplate.convertAndSend(DispatchRabbitConfig.TIMEOUT,
                new com.tomato.dispatch.DispatchMessages.OfferTimeout(orderId, offerId));
        Awaitility.await().atMost(8, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offerId))
                        .isEqualTo("EXPIRED"));
        assertThat(load(rider.id())).isZero();
    }

    @Test
    void cancelRacingAcceptLeavesTerminalOrderAndReleasesAtMostOnce() throws Exception {
        Actor rider = rider(1);
        Actor admin = admin();
        UUID orderId = readyOrder();
        UUID offerId = pendingOffer(rider.id(), orderId);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var accept = pool.submit(() -> { ready.countDown(); start.await(); return accept(rider, offerId); });
            var cancel = pool.submit(() -> { ready.countDown(); start.await(); return changeStatus(admin.token(), orderId, "CANCELLED"); });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            accept.get(10, TimeUnit.SECONDS);
            cancel.get(10, TimeUnit.SECONDS);
        }
        assertThat(jdbc.queryForObject("SELECT status FROM orders WHERE id=?", String.class, orderId)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id=?", String.class, offerId)).isEqualTo("CANCELLED");
        assertThat(load(rider.id())).isZero();
    }

    @Test
    void duplicateRabbitMessagesRemainIdempotentAndOffersEndpointHasExactShape() {
        Actor rider = rider(1);
        ping(rider, LAT, LNG);
        UUID orderId = readyOrder();
        rabbitTemplate.convertAndSend(DispatchRabbitConfig.READY, new DispatchOrder(orderId, 0));
        rabbitTemplate.convertAndSend(DispatchRabbitConfig.READY, new DispatchOrder(orderId, 0));
        awaitOfferCount(orderId, 1);
        var response = offers(rider);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsOnlyKeys("offers");
        List<Map<String, Object>> values = (List<Map<String, Object>>) response.getBody().get("offers");
        assertThat(values).hasSize(1);
        assertThat(values.getFirst().keySet()).containsExactlyInAnyOrder("offer_id", "order_id");
        assertThat(values.getFirst()).containsEntry("order_id", orderId.toString());
    }

    @Test
    void noRiderCreatesBackoffRetryInsteadOfAnOffer() {
        UUID orderId = readyOrder();
        Awaitility.await().atMost(6, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT dispatch_attempt FROM orders WHERE id=?", Integer.class, orderId))
                        .isGreaterThanOrEqualTo(1));
        assertThat(offers(orderId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispatch_outbox WHERE order_id=? " +
                "AND event_type='DISPATCH_ORDER' AND attempt>=1", Integer.class, orderId)).isGreaterThanOrEqualTo(1);
    }

    @Test
    void retriesStopAfterFifteenMinutesAndRiderPingWakesTheOrder() {
        UUID orderId = readyOrder();
        jdbc.update("UPDATE orders SET updated_at=now()-interval '16 minutes' WHERE id=?", orderId);
        int attempt = jdbc.queryForObject("SELECT dispatch_attempt FROM orders WHERE id=?", Integer.class, orderId);
        dispatch.process(orderId, attempt);
        assertThat(redisTemplate.opsForSet().isMember(com.tomato.dispatch.DispatchWakeup.STOPPED_ORDERS,
                orderId + ":" + attempt)).isTrue();
        int dispatchRowsAtStop = jdbc.queryForObject("SELECT count(*) FROM dispatch_outbox WHERE order_id=? " +
                "AND event_type='DISPATCH_ORDER'", Integer.class, orderId);

        Actor rider = rider(1);
        ping(rider, LAT, LNG);
        awaitOfferCount(orderId, 1);
        UUID offerId = jdbc.queryForObject("SELECT id FROM offers WHERE order_id=? AND status='PENDING'", UUID.class, orderId);
        assertThat(accept(rider, offerId).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT assigned_rider_id FROM orders WHERE id=?", UUID.class, orderId))
                .isEqualTo(rider.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM dispatch_outbox WHERE order_id=? " +
                "AND event_type='DISPATCH_ORDER'", Integer.class, orderId)).isGreaterThan(dispatchRowsAtStop);
        assertThat(redisTemplate.opsForSet().isMember(com.tomato.dispatch.DispatchWakeup.STOPPED_ORDERS,
                orderId + ":" + attempt)).isFalse();
    }

    @Test
    void staleRedisWakeMarkerIsDiscardedWhenOrderDoesNotExist() {
        String marker = UUID.randomUUID() + ":2";
        redisTemplate.opsForSet().add(DispatchWakeup.STOPPED_ORDERS, marker);

        dispatchWakeup.wakeStoppedOrders();

        assertThat(redisTemplate.opsForSet().isMember(DispatchWakeup.STOPPED_ORDERS, marker)).isFalse();
    }

    @Test
    void silentRiderIsPrunedFromRedisAndCannotReceiveAnOffer() {
        Actor rider = rider(1);
        ping(rider, LAT, LNG);
        redisTemplate.opsForZSet().add(RiderLocationService.LAST_SEEN, rider.id().toString(),
                (double) System.currentTimeMillis() - 61_000);
        UUID orderId = readyOrder();
        int attempt = jdbc.queryForObject("SELECT dispatch_attempt FROM orders WHERE id=?", Integer.class, orderId);
        dispatch.process(orderId, attempt);
        var remaining = redisTemplate.opsForGeo().position(RiderLocationService.POSITIONS, rider.id().toString());
        assertThat(remaining).hasSize(1);
        assertThat(remaining.getFirst()).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=? AND rider_id=?",
                Integer.class, orderId, rider.id())).isZero();
    }

    private void runTwoWorkers(UUID orderId, int attempt) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { ready.countDown(); start.await(); dispatch.process(orderId, attempt); return null; });
            var two = pool.submit(() -> { ready.countDown(); start.await(); dispatch.process(orderId, attempt); return null; });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            one.get(10, TimeUnit.SECONDS); two.get(10, TimeUnit.SECONDS);
        }
    }

    private UUID readyOrder() {
        try {
        Actor customer = customer();
        Actor restaurant = restaurant();
        Map<String, Object> body = new HashMap<>();
        body.put("restaurant_id", restaurant.id().toString());
        body.put("items", List.of(Map.of("name", "Meal", "qty", 1, "price", 100)));
        body.put("delivery_location", Map.of("lat", LAT, "lng", LNG));
        HttpHeaders headers = headers(customer.token()); headers.set("Idempotency-Key", UUID.randomUUID().toString());
        Map created = http.postForObject(url("/api/orders"), new HttpEntity<>(body, headers), Map.class);
        UUID id = UUID.fromString((String) created.get("id"));
        byte[] webhook = mapper.writeValueAsBytes(Map.of("id", "evt-" + UUID.randomUUID(), "type", "payment.succeeded",
                "data", Map.of("order_id", id.toString(), "amount", 100)));
        long timestamp = Instant.now().getEpochSecond();
        HttpHeaders paymentHeaders = new HttpHeaders(); paymentHeaders.setContentType(MediaType.APPLICATION_JSON);
        paymentHeaders.set("X-Signature", signature(webhook, timestamp));
        http.exchange(url("/api/payments/webhook"), HttpMethod.POST, new HttpEntity<>(webhook, paymentHeaders), Map.class);
        changeStatus(restaurant.token(), id, "ACCEPTED");
        changeStatus(restaurant.token(), id, "READY");
        return id;
        } catch (Exception ex) {
            throw new IllegalStateException("Could not prepare test order", ex);
        }
    }

    private UUID readyOrder(Actor customer, Actor restaurant) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("restaurant_id", restaurant.id().toString());
            body.put("items", List.of(Map.of("name", "Meal", "qty", 1, "price", 100)));
            body.put("delivery_location", Map.of("lat", LAT, "lng", LNG));
            HttpHeaders headers = headers(customer.token());
            headers.set("Idempotency-Key", UUID.randomUUID().toString());
            Map created = http.postForObject(url("/api/orders"), new HttpEntity<>(body, headers), Map.class);
            UUID id = UUID.fromString((String) created.get("id"));
            byte[] webhook = mapper.writeValueAsBytes(Map.of("id", "evt-" + UUID.randomUUID(),
                    "type", "payment.succeeded", "data", Map.of("order_id", id.toString(), "amount", 100)));
            HttpHeaders paymentHeaders = new HttpHeaders();
            paymentHeaders.setContentType(MediaType.APPLICATION_JSON);
            paymentHeaders.set("X-Signature", signature(webhook, Instant.now().getEpochSecond()));
            http.exchange(url("/api/payments/webhook"), HttpMethod.POST, new HttpEntity<>(webhook, paymentHeaders), Map.class);
            changeStatus(restaurant.token(), id, "ACCEPTED");
            changeStatus(restaurant.token(), id, "READY");
            return id;
        } catch (Exception ex) {
            throw new IllegalStateException("Could not prepare test order", ex);
        }
    }

    private UUID pendingOfferId(UUID orderId) {
        return jdbc.queryForObject("SELECT id FROM offers WHERE order_id=? AND status='PENDING' ORDER BY created_at LIMIT 1",
                UUID.class, orderId);
    }

    private UUID pendingOfferRider(UUID orderId) {
        return jdbc.queryForObject("SELECT rider_id FROM offers WHERE order_id=? AND status='PENDING' ORDER BY created_at LIMIT 1",
                UUID.class, orderId);
    }

    private UUID pendingOffer(UUID riderId, UUID orderId) {
        UUID offerId = UUID.randomUUID();
        jdbc.update("UPDATE riders SET active_load=active_load+1 WHERE id=?", riderId);
        jdbc.update("INSERT INTO offers(id,order_id,rider_id,status,expires_at) VALUES(?,?,?,'PENDING',now()+interval '30 seconds')",
                offerId, orderId, riderId);
        return offerId;
    }

    private UUID expiredOffer(UUID riderId, UUID orderId) {
        UUID offerId = UUID.randomUUID();
        jdbc.update("UPDATE riders SET active_load=active_load+1 WHERE id=?", riderId);
        jdbc.update("INSERT INTO offers(id,order_id,rider_id,status,expires_at) VALUES(?,?,?,'PENDING',now()-interval '1 second')",
                offerId, orderId, riderId);
        return offerId;
    }

    private void ping(Actor rider, double lat, double lng) {
        var response = http.exchange(url("/api/riders/" + rider.id() + "/location"), HttpMethod.POST,
                new HttpEntity<>(Map.of("lat", lat, "lng", lng), headers(rider.token())), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map> offers(Actor rider) {
        return http.exchange(url("/api/riders/" + rider.id() + "/offers"), HttpMethod.GET,
                new HttpEntity<>(headers(rider.token())), Map.class);
    }
    private int offers(UUID orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id=? AND status IN ('PENDING','ACCEPTED')",
                Integer.class, orderId);
    }
    private int load(UUID riderId) { return jdbc.queryForObject("SELECT active_load FROM riders WHERE id=?", Integer.class, riderId); }
    private void awaitOfferCount(UUID orderId, int count) {
        Awaitility.await().atMost(8, TimeUnit.SECONDS).untilAsserted(() -> assertThat(offers(orderId)).isEqualTo(count));
    }

    private ResponseEntity<Map> accept(Actor rider, UUID offerId) {
        return http.exchange(url("/api/riders/" + rider.id() + "/offers/" + offerId + "/accept"), HttpMethod.POST,
                new HttpEntity<>(headers(rider.token())), Map.class);
    }
    private ResponseEntity<Map> changeStatus(String token, UUID id, String status) {
        return http.exchange(url("/api/orders/" + id + "/status"), HttpMethod.POST,
                new HttpEntity<>(Map.of("status", status), headers(token)), Map.class);
    }

    private Actor customer() {
        String email = "dispatch-customer-" + UUID.randomUUID() + "@example.test";
        Map registered = http.postForObject(url("/api/auth/register"), Map.of("email", email,
                "password", PASSWORD, "role", "CUSTOMER"), Map.class);
        Map login = http.postForObject(url("/api/auth/login"), Map.of("email", email, "password", PASSWORD), Map.class);
        return new Actor(UUID.fromString((String) registered.get("id")), (String) login.get("token"));
    }
    private Actor restaurant() {
        Map result = http.postForObject(url("/api/eval/actors"), Map.of("riders", 0, "restaurants", 1,
                "customers", 0, "near", Map.of("lat", LAT, "lng", LNG), "rider_capacity", 1), Map.class);
        Map actor = (Map) ((List<?>) result.get("restaurants")).getFirst();
        return new Actor(UUID.fromString((String) actor.get("id")), (String) actor.get("token"));
    }
    private Actor rider(int capacity) {
        Map result = http.postForObject(url("/api/eval/actors"), Map.of("riders", 1, "restaurants", 0,
                "customers", 0, "near", Map.of("lat", LAT, "lng", LNG), "rider_capacity", capacity), Map.class);
        Map actor = (Map) ((List<?>) result.get("riders")).getFirst();
        return new Actor(UUID.fromString((String) actor.get("id")), (String) actor.get("token"));
    }
    private Actor admin() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users(id,email,password_hash,role) VALUES(?,?,?,'ADMIN')", id,
                "dispatch-admin-" + id + "@example.test", "!test-admin-no-login!");
        byte[] key = "module-one-integration-test-secret-32-bytes".getBytes(StandardCharsets.UTF_8);
        String token = io.jsonwebtoken.Jwts.builder().subject(id.toString()).claim("role", "ADMIN")
                .issuedAt(new java.util.Date()).expiration(java.util.Date.from(Instant.now().plusSeconds(3600)))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(key)).compact();
        return new Actor(id, token);
    }
    private String signature(byte[] body, long timestamp) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(WEBHOOK_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }
    private HttpHeaders headers(String token) {
        HttpHeaders result = new HttpHeaders(); result.setBearerAuth(token); result.setContentType(MediaType.APPLICATION_JSON); return result;
    }
    private String url(String path) { return "http://localhost:" + port + path; }
    private record Actor(UUID id, String token) {}
}
