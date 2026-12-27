#!/usr/bin/env python3
"""Sequential end-to-end smoke checks for a deployed Tomato Live app."""
import hashlib
import hmac
import json
import re
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid


WEBHOOK_SECRET = "whsec_aiopen_r2_test"
LAST_STATUS = None
LAST_BODY = b""
SENSITIVE_VALUES = set()


class SmokeFailure(Exception):
    pass


def request(base, method, path, body=None, token=None, headers=None, timeout=20,
            raw_body=None, accept=None):
    global LAST_STATUS, LAST_BODY
    LAST_STATUS, LAST_BODY = None, b""
    data = raw_body
    request_headers = {"Accept": accept or "application/json"}
    if body is not None:
        data = json.dumps(body, separators=(",", ":")).encode("utf-8")
    if data is not None:
        request_headers["Content-Type"] = "application/json"
    if token:
        request_headers["Authorization"] = "Bearer " + token
    if headers:
        request_headers.update(headers)
    req = urllib.request.Request(base + path, data=data, headers=request_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            LAST_STATUS, LAST_BODY = response.status, response.read()
            return LAST_STATUS, LAST_BODY
    except urllib.error.HTTPError as exc:
        LAST_STATUS, LAST_BODY = exc.code, exc.read()
        return LAST_STATUS, LAST_BODY


def json_request(base, method, path, body=None, token=None, headers=None, timeout=20):
    status, raw = request(base, method, path, body, token, headers, timeout)
    try:
        value = json.loads(raw) if raw else {}
    except (UnicodeDecodeError, json.JSONDecodeError):
        value = {}
    collect_tokens(value)
    return status, value


def collect_tokens(value):
    if isinstance(value, dict):
        for key, child in value.items():
            if "token" in key.lower() and isinstance(child, str) and child:
                SENSITIVE_VALUES.add(child)
            collect_tokens(child)
    elif isinstance(value, list):
        for child in value:
            collect_tokens(child)


def safe_response_body(raw):
    try:
        value = json.loads(raw) if raw else None
    except (UnicodeDecodeError, json.JSONDecodeError):
        value = None
    if value is not None:
        def redact(item):
            if isinstance(item, dict):
                return {key: "[REDACTED]" if any(word in key.lower() for word in
                        ("token", "secret", "password", "api_key")) else redact(child)
                        for key, child in item.items()}
            if isinstance(item, list):
                return [redact(child) for child in item]
            if isinstance(item, str):
                return redact_text(item)
            return item
        return json.dumps(redact(value), ensure_ascii=False)
    return redact_text(raw.decode("utf-8", "replace")) if raw else "<empty response body>"


def redact_text(text):
    for value in sorted(SENSITIVE_VALUES, key=len, reverse=True):
        text = text.replace(value, "[REDACTED]")
    return re.sub(r"eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+", "[REDACTED]", text)


def fail(reason):
    status = str(LAST_STATUS) if LAST_STATUS is not None else "unavailable"
    body = safe_response_body(LAST_BODY)
    raise SmokeFailure(reason + " (HTTP " + status + "; response body: " + body + ")")


def require(condition, reason):
    if not condition:
        fail(reason)


def bearer_call(base, method, path, body, token):
    return json_request(base, method, path, body, token)


def sign(timestamp, raw):
    message = str(timestamp).encode() + b"." + raw
    digest = hmac.new(WEBHOOK_SECRET.encode(), message, hashlib.sha256).hexdigest()
    return "t=" + str(timestamp) + ",v1=" + digest


def health_check(base):
    deadline = time.monotonic() + 180
    last = "no response yet"
    while time.monotonic() < deadline:
        try:
            status, raw = request(base, "GET", "/health", timeout=8)
            data = json.loads(raw) if raw else {}
            if status == 200 and str(data.get("status", "")).upper() == "UP":
                print("PASS health: app is UP (HTTP 200)")
                return
            last = "health did not report UP"
        except (OSError, ValueError, urllib.error.URLError) as exc:
            last = type(exc).__name__
        time.sleep(3)
    fail("health did not become UP within 3 minutes (" + last + ")")


def run(base):
    health_check(base)

    status, actors = json_request(base, "POST", "/api/eval/actors", {
        "riders": 2, "restaurants": 1, "customers": 1,
        "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2,
    })
    require(status == 201 and len(actors.get("riders", [])) == 2 and
            len(actors.get("restaurants", [])) == 1 and len(actors.get("customers", [])) == 1,
            "eval actors request failed or returned unexpected counts")
    rider = actors["riders"][0]
    restaurant = actors["restaurants"][0]
    customer = actors["customers"][0]
    print("PASS eval actors: created 2 riders, 1 restaurant, 1 customer")

    alias_status, alias_order = json_request(base, "POST", "/api/orders", {
        "restaurantId": actors["restaurants"][0]["id"],
        "items": [{"quantity": 2, "unit_price": 50}],
        "lat": 12.974, "lng": 77.597,
    }, customer["token"], {"Idempotency-Key": "smoke-alias-" + str(uuid.uuid4())})
    require(alias_status == 201 and alias_order.get("total") == 100 and
            len(alias_order.get("items", [])) == 1 and alias_order["items"][0].get("qty") == 2,
            "alias-shaped order creation failed")
    print("PASS order aliases: restaurantId, quantity, unit_price and top-level coordinates accepted")

    order_body = {
        "restaurant_id": restaurant["id"],
        "items": [{"name": "Smoke test order", "qty": 1, "price": 100}],
        "delivery_location": {"lat": 12.975, "lng": 77.598},
    }
    key = "smoke-" + str(uuid.uuid4())
    status1, order1 = json_request(base, "POST", "/api/orders", order_body, customer["token"],
                                   {"Idempotency-Key": key})
    require(status1 == 201 and order1.get("id"), "customer order creation failed")
    order_id = order1["id"]
    status2, order2 = json_request(base, "POST", "/api/orders", order_body, customer["token"],
                                   {"Idempotency-Key": key})
    status3, repeated = json_request(base, "POST", "/api/orders", order_body, customer["token"],
                                     {"Idempotency-Key": key})
    changed = dict(order_body)
    changed["items"] = [{"name": "Different smoke order", "qty": 1, "price": 101}]
    status4, _ = json_request(base, "POST", "/api/orders", changed, customer["token"],
                              {"Idempotency-Key": key})
    require(status3 == 200 and repeated.get("id") == order_id and status4 == 409,
            "same key did not replay the same order and reject a changed body with 409")
    print("PASS order idempotency: replay returned same order; changed body returned 409")

    event = {"id": "smoke-" + str(uuid.uuid4()), "type": "payment.succeeded",
             "data": {"order_id": order_id, "amount": order1.get("total", order2.get("total"))}}
    raw = json.dumps(event, separators=(",", ":")).encode()
    signature = sign(int(time.time()), raw)
    code, _ = request(base, "POST", "/api/payments/webhook", raw_body=raw,
                      headers={"X-Signature": signature})
    replay_code, _ = request(base, "POST", "/api/payments/webhook", raw_body=raw,
                             headers={"X-Signature": signature})
    forged_code, _ = request(base, "POST", "/api/payments/webhook", raw_body=raw,
                             headers={"X-Signature": sign(int(time.time()), raw)[:-1] + "0"})
    old_code, _ = request(base, "POST", "/api/payments/webhook", raw_body=raw,
                          headers={"X-Signature": sign(int(time.time()) - 3600, raw)})
    status, paid = json_request(base, "GET", "/api/orders/" + order_id, token=customer["token"])
    require(200 <= code < 300 and replay_code == 409 and forged_code == 401 and old_code == 401 and
            status == 200 and paid.get("paid_at"),
            "webhook payment, replay, forged-signature, or stale-timestamp check failed")
    print("PASS payment webhook: paid order; duplicate 409; forged and stale signatures rejected")

    code, _ = json_request(base, "POST", "/api/orders/" + order_id + "/status",
                           {"status": "ACCEPTED"}, restaurant["token"])
    ready_code, _ = json_request(base, "POST", "/api/orders/" + order_id + "/status",
                                 {"status": "READY"}, restaurant["token"])
    illegal_code, _ = json_request(base, "POST", "/api/orders/" + order_id + "/status",
                                   {"status": "DELIVERED"}, restaurant["token"])
    require(200 <= code < 300 and 200 <= ready_code < 300 and illegal_code == 409,
            "restaurant state transitions or illegal-transition rejection failed")
    print("PASS order states: ACCEPTED then READY; illegal transition returned 409")

    location_code, _ = json_request(base, "POST", "/api/riders/" + rider["id"] + "/location",
                                    {"lat": 12.9716, "lng": 77.5946}, rider["token"])
    require(200 <= location_code < 300, "rider location update failed")
    offer = None
    deadline = time.monotonic() + 50
    while time.monotonic() < deadline:
        offers_code, offers = json_request(base, "GET", "/api/riders/" + rider["id"] + "/offers",
                                           token=rider["token"], timeout=10)
        require(offers_code == 200, "rider offers request failed")
        offer = next((item for item in offers.get("offers", []) if item.get("order_id") == order_id), None)
        if offer:
            break
        time.sleep(2)
    require(offer is not None, "no offer for the ready order appeared within 50 seconds")
    accepted_code, _ = json_request(base, "POST", "/api/riders/" + rider["id"] + "/offers/" +
                                    offer["offer_id"] + "/accept", token=rider["token"])
    again_code, _ = json_request(base, "POST", "/api/riders/" + rider["id"] + "/offers/" +
                                 offer["offer_id"] + "/accept", token=rider["token"])
    require(200 <= accepted_code < 300 and again_code == 409, "offer acceptance or duplicate-accept rejection failed")
    print("PASS rider dispatch: location sent, offer listed and accepted; second accept returned 409")

    # Open the stream and provoke live events while the reader is active.
    sse_events = []
    sse_snapshot = {}
    sse_error = []
    sse_req = urllib.request.Request(base + "/api/orders/" + order_id + "/track",
                                     headers={"Accept": "text/event-stream",
                                              "Authorization": "Bearer " + customer["token"]})
    try:
        stream = urllib.request.urlopen(sse_req, timeout=15)
    except urllib.error.HTTPError as exc:
        global LAST_STATUS, LAST_BODY
        LAST_STATUS, LAST_BODY = exc.code, exc.read()
        fail("customer SSE connection failed")

    def read_events():
        try:
            started = time.monotonic()
            for line in stream:
                if line.startswith(b"event:"):
                    sse_events.append(line.decode("utf-8", "replace").split(":", 1)[1].strip())
                elif line.startswith(b"data:") and "snapshot" in sse_events:
                    try:
                        sse_snapshot.update(json.loads(line.decode("utf-8", "replace").split(":", 1)[1]))
                    except (UnicodeDecodeError, json.JSONDecodeError):
                        pass
                if time.monotonic() - started >= 10:
                    break
        except (OSError, ValueError, AttributeError) as exc:
            sse_error.append(type(exc).__name__)
        finally:
            try:
                stream.close()
            except OSError:
                pass

    reader = threading.Thread(target=read_events, daemon=True)
    reader.start()
    time.sleep(0.5)
    picked_code, _ = json_request(base, "POST", "/api/orders/" + order_id + "/status",
                                  {"status": "PICKED_UP"}, rider["token"])
    ping_code, _ = json_request(base, "POST", "/api/riders/" + rider["id"] + "/location",
                                {"lat": 12.972, "lng": 77.595}, rider["token"])
    time.sleep(9)
    try:
        stream.close()
    except OSError:
        pass
    reader.join(timeout=2)
    # A second customer uses normal public registration/login, solely for the ownership check.
    email = "smoke-" + str(uuid.uuid4()) + "@example.invalid"
    password = "SmokeTest-" + str(uuid.uuid4())
    reg_code, _ = json_request(base, "POST", "/api/auth/register",
                               {"email": email, "password": password, "role": "CUSTOMER"})
    login_code, other = json_request(base, "POST", "/api/auth/login",
                                     {"email": email, "password": password})
    other_token = other.get("token")
    forbidden_code, _ = json_request(base, "GET", "/api/orders/" + order_id,
                                     token=other_token) if other_token else (0, {})
    required_events = {"snapshot", "status", "location", "eta"}
    require(200 <= picked_code < 300 and 200 <= ping_code < 300 and
            required_events.issubset(set(sse_events)) and 200 <= reg_code < 300 and
            200 <= login_code < 300 and forbidden_code == 403 and
            str(sse_snapshot.get("rider_id")) == rider["id"],
            "SSE events or other-customer 403 check failed")
    print("PASS tracking: snapshot, status, location and ETA events; snapshot confirms assignment; other customer got 403")

    support_code, support = json_request(base, "POST", "/api/support/ask",
                                         {"order_id": order_id, "question": "Where is my order?"},
                                         customer["token"], timeout=60)
    require(200 <= support_code < 300 and isinstance(support.get("answer"), str) and support["answer"].strip(),
            "support did not return an answer")
    print("PASS support: returned a non-empty answer")

    dispatch_code, dispatch_status = json_request(base, "GET", "/api/dispatch/status")
    required_status_fields = {"ready_waiting", "riders_online", "surge_level", "surge_enabled",
                              "batching_enabled", "batched_assignments", "rate_limit_per_minute"}
    require(dispatch_code == 200 and required_status_fields == set(dispatch_status),
            "public dispatch status did not return the expected aggregate response")
    print("PASS dispatch status: public aggregate endpoint returned the expected fields")


def main():
    if len(sys.argv) != 2:
        print("Usage: python live_smoke_test.py BASE_URL", file=sys.stderr)
        return 2
    base = sys.argv[1].rstrip("/")
    try:
        run(base)
    except SmokeFailure as exc:
        print("FAIL smoke test: " + str(exc))
        return 1
    except Exception as exc:
        print("FAIL smoke test: request or response error (" + type(exc).__name__ + "; HTTP " +
              (str(LAST_STATUS) if LAST_STATUS is not None else "unavailable") + "; response body: " +
              safe_response_body(LAST_BODY) + ")")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
