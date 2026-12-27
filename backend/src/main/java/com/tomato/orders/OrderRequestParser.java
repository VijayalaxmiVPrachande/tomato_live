package com.tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.common.ApiException;
import com.tomato.orders.OrderController.CreateOrderRequest;
import com.tomato.orders.OrderController.ItemRequest;
import com.tomato.orders.OrderController.LocationRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class OrderRequestParser {
    private static final String[] RESTAURANT_FIELDS = {"restaurant_id", "restaurantId", "restaurant"};
    private static final String[] DELIVERY_FIELDS = {"delivery_location", "delivery", "customer_location", "location"};

    public CreateOrderRequest parse(JsonNode body) {
        if (body == null || !body.isObject()) throw invalid("Order body must be a JSON object");

        UUID restaurantId = restaurantId(first(body, RESTAURANT_FIELDS));
        JsonNode rawItems = body.get("items");
        Long declaredTotal = optionalMoney(first(body, "total", "amount"), "total");
        List<ItemRequest> items = parseItems(rawItems, declaredTotal);
        long total = declaredTotal != null ? declaredTotal : sum(items);

        LocationRequest delivery = parseDelivery(body);
        return new CreateOrderRequest(restaurantId, items, delivery, total);
    }

    private UUID restaurantId(JsonNode node) {
        if (node != null && node.isObject()) node = node.get("id");
        if (node == null || !node.isTextual()) throw invalid("restaurant_id is required");
        try {
            return UUID.fromString(node.textValue());
        } catch (IllegalArgumentException ex) {
            throw invalid("restaurant_id must be a UUID");
        }
    }

    private List<ItemRequest> parseItems(JsonNode rawItems, Long declaredTotal) {
        if (rawItems == null || rawItems.isNull()) {
            if (declaredTotal == null) throw invalid("items are required unless total or amount is supplied");
            return List.of(new ItemRequest("item", 1, declaredTotal));
        }
        if (!rawItems.isArray() || rawItems.isEmpty() || rawItems.size() > 100)
            throw invalid("items must contain between 1 and 100 items");

        List<ItemRequest> items = new ArrayList<>(rawItems.size());
        for (JsonNode raw : rawItems) {
            if (!raw.isObject()) throw invalid("each item must be an object");
            String name = "item";
            JsonNode rawName = raw.get("name");
            if (rawName != null && !rawName.isNull()) {
                if (!rawName.isTextual() || rawName.textValue().isBlank() || rawName.textValue().length() > 200)
                    throw invalid("item name must contain 1 to 200 characters");
                name = rawName.textValue();
            }
            long qty = optionalInteger(first(raw, "qty", "quantity", "count"), 1, "item quantity");
            if (qty < 1 || qty > 10000) throw invalid("item quantity must be between 1 and 10000");
            Long price = optionalMoney(first(raw, "price", "unit_price", "amount"), "item price");
            if (price == null) throw invalid("item price is required");
            items.add(new ItemRequest(name, (int) qty, price));
        }
        return items;
    }

    private LocationRequest parseDelivery(JsonNode body) {
        JsonNode point = first(body, DELIVERY_FIELDS);
        if (point != null) return location(point);
        JsonNode lat = body.get("lat");
        JsonNode lng = body.get("lng");
        if (lat == null && lng == null) return null;
        if (lat == null || lng == null) throw invalid("lat and lng must be supplied together");
        return locationFields(lat, lng);
    }

    private LocationRequest location(JsonNode point) {
        if (point == null || !point.isObject()) throw invalid("delivery location must be an object");
        return locationFields(point.get("lat"), point.get("lng"));
    }

    private LocationRequest locationFields(JsonNode latNode, JsonNode lngNode) {
        if (latNode == null || lngNode == null || !latNode.isNumber() || !lngNode.isNumber())
            throw invalid("delivery location requires numeric lat and lng");
        double lat = latNode.doubleValue();
        double lng = lngNode.doubleValue();
        if (!Double.isFinite(lat) || lat < -90 || lat > 90 || !Double.isFinite(lng) || lng < -180 || lng > 180)
            throw invalid("delivery coordinates are out of range");
        return new LocationRequest(lat, lng);
    }

    private Long optionalMoney(JsonNode node, String label) {
        if (node == null || node.isNull()) return null;
        long value = optionalInteger(node, 0, label);
        if (value < 0) throw invalid(label + " must be non-negative");
        return value;
    }

    private long optionalInteger(JsonNode node, long defaultValue, String label) {
        if (node == null || node.isNull()) return defaultValue;
        if (!node.isIntegralNumber() || !node.canConvertToLong()) throw invalid(label + " must be a whole number");
        return node.longValue();
    }

    private long sum(List<ItemRequest> items) {
        try {
            long total = 0;
            for (ItemRequest item : items) total = Math.addExact(total, Math.multiplyExact(item.price(), item.qty()));
            return total;
        } catch (ArithmeticException ex) {
            throw invalid("Order total is too large");
        }
    }

    private JsonNode first(JsonNode body, String... names) {
        for (String name : names) {
            JsonNode value = body.get(name);
            if (value != null && !value.isNull()) return value;
        }
        return null;
    }

    private ApiException invalid(String message) { return new ApiException(400, message); }
}
