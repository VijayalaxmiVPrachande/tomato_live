#!/usr/bin/env python3
"""Standard-library load simulator for the local Tomato Live API."""
import argparse
import concurrent.futures
import hashlib
import hmac
import json
import os
import random
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid

REQUEST_METRICS_LOCK = threading.Lock()
REQUEST_METRICS = {"count": 0, "total_seconds": 0.0}


def request(base, method, path, body=None, token=None, headers=None, timeout=45):
    started = time.perf_counter()
    data = None if body is None else json.dumps(body, separators=(",", ":")).encode()
    request_headers = {"Accept": "application/json"}
    if data is not None:
        request_headers["Content-Type"] = "application/json"
    if token:
        request_headers["Authorization"] = "Bearer " + token
    if headers:
        request_headers.update(headers)
    req = urllib.request.Request(base + path, data=data, headers=request_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        try:
            result = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            result = {}
        return exc.code, result
    finally:
        elapsed = time.perf_counter() - started
        with REQUEST_METRICS_LOCK:
            REQUEST_METRICS["count"] += 1
            REQUEST_METRICS["total_seconds"] += elapsed


def hmac_header(secret, raw_body):
    timestamp = str(int(time.time()))
    digest = hmac.new(secret.encode(), timestamp.encode() + b"." + raw_body, hashlib.sha256).hexdigest()
    return "t=" + timestamp + ",v1=" + digest


def api(base, method, path, body=None, token=None, headers=None):
    status, result = request(base, method, path, body, token, headers)
    if not 200 <= status < 300:
        message = result.get("message", "request failed") if isinstance(result, dict) else "request failed"
        raise RuntimeError(f"HTTP {status}: {message}")
    return result


def process_order(base, secret, customer, restaurant, index):
    order = api(base, "POST", "/api/orders", {
        "restaurant_id": restaurant["id"],
        "items": [{"name": "Simulator meal", "qty": 1, "price": 100}],
        "delivery_location": {"lat": 12.975 + (index % 20) * 0.0002,
                              "lng": 77.596 + (index % 20) * 0.0002},
    }, customer["token"], {"Idempotency-Key": str(uuid.uuid4())})
    order_id = order["id"]
    event = {"id": "sim-" + str(uuid.uuid4()), "type": "payment.succeeded",
             "data": {"order_id": order_id, "amount": order["total"]}}
    raw = json.dumps(event, separators=(",", ":")).encode()
    api(base, "POST", "/api/payments/webhook", event, headers={"X-Signature": hmac_header(secret, raw)})
    api(base, "POST", f"/api/orders/{order_id}/status", {"status": "ACCEPTED"}, restaurant["token"])
    api(base, "POST", f"/api/orders/{order_id}/status", {"status": "READY"}, restaurant["token"])
    return order_id


def rider_loop(base, rider, stop_at, seed, rider_count, counts, counter_lock):
    rng = random.Random(seed)
    token = rider["token"]
    rider_id = rider["id"]
    seen = set()
    poll_number = 0
    # Spread the initial requests across five seconds to avoid a synthetic
    # 100-request burst; each rider still pings on a five second cadence.
    due = time.monotonic() + (seed % rider_count) * 5.0 / rider_count
    while due < stop_at:
        lat = 12.9716 + rng.uniform(-0.012, 0.012)
        lng = 77.5946 + rng.uniform(-0.012, 0.012)
        try:
            api(base, "POST", f"/api/riders/{rider_id}/location", {"lat": lat, "lng": lng}, token)
            with counter_lock:
                counts["pings"] += 1
        except Exception:
            with counter_lock:
                counts["rider_errors"] += 1
        if poll_number % 3 == 0:
            try:
                offers = api(base, "GET", f"/api/riders/{rider_id}/offers", token=token).get("offers", [])
                for offer in offers:
                    offer_id = offer["offer_id"]
                    if offer_id in seen:
                        continue
                    seen.add(offer_id)
                    roll = uuid.UUID(offer_id).int % 20
                    try:
                        if roll < 2:
                            with counter_lock:
                                counts["left_to_expire"] += 1
                        elif roll < 5:
                            api(base, "POST", f"/api/riders/{rider_id}/offers/{offer_id}/reject", token=token)
                            with counter_lock:
                                counts["rejected"] += 1
                        else:
                            api(base, "POST", f"/api/riders/{rider_id}/offers/{offer_id}/accept", token=token)
                            with counter_lock:
                                counts["accepted"] += 1
                    except Exception:
                        with counter_lock:
                            counts["offer_errors"] += 1
            except Exception:
                with counter_lock:
                    counts["rider_errors"] += 1
        due += 5
        poll_number += 1
        time.sleep(max(0, due - time.monotonic()))


def db_summary(customer_ids, db_name, db_user, db_host=None, db_port=5433):
    ids = ",".join("'" + value.replace("'", "") + "'::uuid" for value in customer_ids)
    sql = f"""
WITH scope_orders AS (
  SELECT id,created_at,assigned_rider_id FROM orders WHERE customer_id IN ({ids})
), active_violations AS (
  SELECT count(*) AS amount FROM (SELECT order_id FROM offers WHERE status IN ('PENDING','ACCEPTED')
    AND order_id IN (SELECT id FROM scope_orders) GROUP BY order_id HAVING count(*)>1) q
), assignment_times AS (
  SELECT s.id,min(extract(epoch FROM (f.updated_at-s.created_at))) AS seconds
  FROM scope_orders s JOIN offers f ON f.order_id=s.id AND f.status IN ('ACCEPTED','COMPLETED')
  GROUP BY s.id
)
SELECT (SELECT amount FROM active_violations),
       (SELECT count(*) FROM riders WHERE active_load>capacity),
       (SELECT count(*) FROM offers f JOIN scope_orders s ON s.id=f.order_id
          WHERE f.status='ACCEPTED' AND f.updated_at>f.expires_at),
       (SELECT count(*) FROM scope_orders WHERE assigned_rider_id IS NOT NULL),
       (SELECT count(*) FROM scope_orders WHERE assigned_rider_id IS NULL),
       coalesce((SELECT round(avg(seconds)::numeric,2) FROM assignment_times),0),
       (SELECT count(*) FROM scope_orders)
"""
    if db_host:
        command = ["psql", "-h", db_host, "-p", str(db_port), "-U", db_user, "-d", db_name,
                   "-A", "-t", "-F", "|", "-c", sql]
        env = os.environ.copy()
        env["PGPASSWORD"] = os.environ.get("DATABASE_PASSWORD", "")
    else:
        command = ["docker", "compose", "exec", "-T", "postgres", "psql", "-U", db_user, "-d", db_name,
                   "-A", "-t", "-F", "|", "-c", sql]
        env = None
    result = subprocess.run(command, capture_output=True, text=True, check=False, env=env)
    if result.returncode:
        raise RuntimeError("Database verification via Compose psql failed; check that project PostgreSQL is running.")
    values = result.stdout.strip().split("|")
    if len(values) != 7:
        raise RuntimeError("Database verification returned an unexpected result.")
    return tuple(float(value) if i == 5 else int(value) for i, value in enumerate(values))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base_url", help="Base URL, for example http://localhost:8080")
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--orders", type=int, default=300)
    parser.add_argument("--duration", type=int, default=120, help="order generation window in seconds")
    parser.add_argument("--drain", type=int, default=40, help="extra time for offers and dispatch retries")
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--near-lat", type=float, default=12.9716)
    parser.add_argument("--near-lng", type=float, default=77.5946)
    parser.add_argument("--db-name", default=os.environ.get("DATABASE_NAME", "tomato_live"))
    parser.add_argument("--db-user", default=os.environ.get("DATABASE_USERNAME", "tomato"))
    parser.add_argument("--db-host", help="connect with local psql instead of docker compose exec")
    parser.add_argument("--db-port", type=int, default=5433)
    args = parser.parse_args()
    if min(args.riders, args.orders, args.duration, args.capacity) < 1:
        parser.error("riders, orders, duration, and capacity must be positive")
    secret = os.environ.get("PAYMENT_WEBHOOK_SECRET")
    if not secret:
        parser.error("PAYMENT_WEBHOOK_SECRET must be set in the environment")

    started = time.monotonic()
    actors = api(args.base_url.rstrip("/"), "POST", "/api/eval/actors", {
        "riders": args.riders, "restaurants": 1, "customers": args.orders,
        "near": {"lat": args.near_lat, "lng": args.near_lng}, "rider_capacity": args.capacity,
    })
    riders = actors["riders"]
    restaurant = actors["restaurants"][0]
    customers = actors["customers"]
    if len(riders) != args.riders or len(customers) != args.orders:
        raise RuntimeError("Eval actor service returned counts different from the requested counts.")

    counts = {"pings": 0, "rider_errors": 0, "offer_errors": 0, "accepted": 0, "rejected": 0,
              "left_to_expire": 0, "order_errors": 0, "error_samples": []}
    counter_lock = threading.Lock()
    run_started = time.monotonic()
    order_stop = run_started + args.duration
    finish_at = order_stop + args.drain
    # The request schedule already supplies the target arrival rate; a modest
    # worker cap avoids flooding the app with queued duplicate work.
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=min(24, max(16, args.orders // 12)))
    rider_threads = [threading.Thread(target=rider_loop,
                    args=(args.base_url.rstrip("/"), rider, finish_at, index, args.riders, counts, counter_lock), daemon=True)
                    for index, rider in enumerate(riders)]
    for thread in rider_threads:
        thread.start()

    futures = []
    interval = args.duration / args.orders
    try:
        for index, customer in enumerate(customers):
            due = run_started + index * interval
            time.sleep(max(0, due - time.monotonic()))
            futures.append(pool.submit(process_order, args.base_url.rstrip("/"), secret, customer,
                                       restaurant, index))
        for future in concurrent.futures.as_completed(futures):
            try:
                future.result()
            except Exception as exc:
                with counter_lock:
                    counts["order_errors"] += 1
                    if len(counts["error_samples"]) < 5:
                        counts["error_samples"].append(str(exc)[:180])
    finally:
        for thread in rider_threads:
            thread.join(timeout=max(1, args.drain + 10))
        pool.shutdown(wait=True)

    customer_ids = [customer["id"] for customer in customers]
    multi_active, over_capacity, late_accepted, assigned, unassigned, average, total = db_summary(
        customer_ids, args.db_name, args.db_user, args.db_host, args.db_port)
    elapsed = time.monotonic() - started
    print("Tomato Live simulator summary (database verified)")
    print(f"Orders requested: {args.orders}; persisted: {total}; generation window: {args.duration}s; total elapsed: {elapsed:.1f}s")
    print(f"Assigned orders: {assigned}; unassigned orders: {unassigned}; average assignment time: {average:.2f}s")
    print(f"Riders: {args.riders}; capacity each: {args.capacity}; location pings: {counts['pings']}")
    print(f"Offer actions: accepted={counts['accepted']}, rejected={counts['rejected']}, left to expire={counts['left_to_expire']}")
    print(f"Request failures: orders={counts['order_errors']}, rider/offer={counts['rider_errors'] + counts['offer_errors']}")
    with REQUEST_METRICS_LOCK:
        avg_ms = 1000 * REQUEST_METRICS["total_seconds"] / max(1, REQUEST_METRICS["count"])
    print(f"Average API response time: {avg_ms:.1f} ms across {REQUEST_METRICS['count']} requests")
    for sample in counts["error_samples"]:
        print(f"Sample order failure: {sample}")
    print(f"DB invariant violations: multiple active offers/order={multi_active}, riders over capacity={over_capacity}, accepted after expiry={late_accepted}")
    if (total != args.orders or unassigned + assigned != total or
            multi_active != 0 or over_capacity != 0 or late_accepted != 0 or
            counts["order_errors"] != 0 or counts["rider_errors"] + counts["offer_errors"] != 0):
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
