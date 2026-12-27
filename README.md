# Tomato Live

Tomato Live is a Spring Boot API for ordering, signed payment notifications, rider dispatch, live tracking, and order support. PostgreSQL/PostGIS is authoritative for orders and dispatch; Redis stores rider presence; RabbitMQ carries dispatch jobs. The API is documented in Swagger UI at `/docs`.

## Start here (for reviewers)

| What | Where |
|---|---|
| Live API | <https://tomato-live-3kfl.onrender.com> |
| API docs | <https://tomato-live-3kfl.onrender.com/docs> |
| Health | <https://tomato-live-3kfl.onrender.com/health> |
| Dispatch and bonus status | <https://tomato-live-3kfl.onrender.com/api/dispatch/status> |

This is a backend only project; a frontend was optional. The free server sleeps when idle, so the first request can take about two minutes.

## Test logins

Demo customer (public, for testing only): `demo.customer@tomato.test` / `TomatoDemo-2026`, using `POST /api/auth/login`.

For restaurant and rider access, create ready-to-use actors with tokens:

```sh
curl -X POST https://tomato-live-3kfl.onrender.com/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
```

Publicly registered restaurant and rider accounts do not yet get a location or capacity profile, so use these actors for the order flow. There is no admin test login. For an admin login, set both `ADMIN_EMAIL` and `ADMIN_PASSWORD` before startup.

## Feature status

| Item | Status |
|---|---|
| M1 Auth and roles | Working, with the profile and admin gaps noted above |
| M2 State machine and idempotency | Working |
| M3 Rider locations | Working |
| M4 Dispatch | Working |
| M5 Live tracking and ETA | Working |
| M6 Payments | Working |
| M7 AI support | Support answers work; delay reason is returned per order, with no separate ops report |
| G1 Race tests | Done |
| G2 Simulator | Done |
| Bonus | Rate limiting checked live; batching and surge tested locally and enabled live |

## Where it is deployed, and why

| Service | Used for | Why |
|---|---|---|
| GitHub | Public source code | Required by the brief; Render deploys from it |
| Render Web Service (Docker) | Runs the Spring Boot app | Free plan with a public HTTPS URL |
| Neon PostgreSQL + PostGIS | Orders, offers, payments | Source of truth; the database enforces the dispatch rules |
| Render Key Value (Redis) | Rider positions | Geo queries for nearest rider, without frequent writes to PostgreSQL |
| CloudAMQP (RabbitMQ) | Dispatch jobs, retries, offer timeouts | Dispatch never runs inside the HTTP request |
| Gemini API | AI support wording | Answers use order tools, with a template fallback |

## How the requirements are met

| Requirement | Implementation |
|---|---|
| Auth and roles | JWT, input validation, one error format. Admin cannot be registered publicly |
| State machine | PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, plus role-based cancellation. Acceptance requires payment |
| Idempotency | `Idempotency-Key`, unique per customer; a changed body returns 409 |
| Rider locations | Redis GEO plus a last-seen set; riders silent for 60 seconds are dropped |
| Dispatch | Nearest free rider in 3, 5, then 8 km; 30 second offers; transactional outbox |
| Live tracking | Server-Sent Events for status, assignment, location and ETA |
| Payments | HMAC-SHA256 signature, 5 minute window, each event processed once |
| AI support | Read-only order tools; delay reason classified in Java |
| Bonus | Rate limiting, batching, surge-aware assignment |

### No double assignment

1. A partial unique index allows only one pending or accepted offer per order.
2. A rider slot is reserved with one atomic update that succeeds only while load is below capacity.
3. The order row is locked while an offer is created or accepted.

### Accept after the timeout

An accept succeeds only if the offer is still pending and not expired. Otherwise it returns 409, and an expired offer releases the rider's slot so the order can be offered again.

### How location writes scale

Each ping is written to Redis, not PostgreSQL. A larger system could split positions by city or area; this is not implemented.

## Test results

- `mvn clean verify`: 53 tests, 0 failures, 0 errors.
- Live smoke test (27 December 2026): all 10 checks passed.
- Local load test (app limited to 1 CPU and 512 MB): 300 orders saved, 198 assigned, 0 request failures, 0 orders with two active offers, 0 riders over capacity, 0 late accepts. The free live server is much smaller, so these timings do not describe it.

## Local setup

Needs Java 21+, Docker and Python 3. Copy `.env.example` to `.env`, set `JWT_SECRET` (and `GEMINI_API_KEY` for AI support), then:

```powershell
docker compose up -d
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*([^#=\s]+)\s*=(.*)$') {
    [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2].Trim(), 'Process')
  }
}
cd backend
mvn spring-boot:run
```

Then open `http://localhost:8080/docs`.

## Settings

See `.env.example`. The live service needs `DATABASE_URL`, `REDIS_URL`, `RABBITMQ_URL`, `JWT_SECRET`, `PAYMENT_WEBHOOK_SECRET`, `GEMINI_API_KEY` (optional) and `EVAL_ACTORS_ENABLED=true` for evaluation. Bonus switches: `DISPATCH_BATCHING_ENABLED` and `DISPATCH_SURGE_ENABLED`.

## API use

Register an account and log in. Public registration supports `CUSTOMER`, `RESTAURANT`, or `RIDER`; it cannot create an admin. Login returns a 24-hour JWT. To provision an admin, set both `ADMIN_EMAIL` and `ADMIN_PASSWORD` before startup. The email is lowercased and the password is stored as a BCrypt hash. Startup creates the user only if the email is absent; it does not change an existing user's role or password. Leave either variable empty to skip provisioning.

```http
POST /api/auth/register
Content-Type: application/json

{"email":"customer@example.test","password":"strong-password-123","role":"CUSTOMER"}
```

```http
POST /api/auth/login
Content-Type: application/json

{"email":"customer@example.test","password":"strong-password-123"}
```

Use the returned `token` as `Authorization: Bearer <token>` on authenticated calls.

### API reference

| Method and path | Access | Body or behavior |
|---|---|---|
| `POST /api/auth/register` | Public | `{"email":"...","password":"...","role":"CUSTOMER"}` |
| `POST /api/auth/login` | Public | `{"email":"...","password":"..."}`; returns `{"token":"..."}` |
| `POST /api/orders` | Customer | `Idempotency-Key`; `{"restaurant_id":"uuid","items":[{"name":"Meal","qty":1,"price":100}],"delivery_location":{"lat":12.97,"lng":77.59}}` |
| `GET /api/orders/{id}` | Customer, owning restaurant, assigned rider, admin | Returns order and items |
| `POST /api/orders/{id}/status` | Role and ownership dependent | `{"status":"ACCEPTED"}`; allowed state transitions are enforced by the server |
| `GET /api/orders/{id}/track` | Owning customer | `text/event-stream`; sends `snapshot`, `status`, `assignment`, `location`, and `eta` events; heartbeat comments every 15 seconds |
| `POST /api/riders/{id}/location` | That rider | `{"lat":12.97,"lng":77.59}` |
| `GET /api/riders/{id}/offers` | That rider | Returns only pending, unexpired offers as `{"offers":[{"offer_id":"uuid","order_id":"uuid"}]}` |
| `POST /api/riders/{id}/offers/{offerId}/accept` | That rider | Accepts a pending offer before expiry |
| `POST /api/riders/{id}/offers/{offerId}/reject` | That rider | Rejects a pending offer and releases its capacity reservation once |
| `POST /api/payments/webhook` | Signed request, no JWT | Payment event described below |
| `POST /api/support/ask` | Owning customer | `{"order_id":"uuid","question":"Where is my order?"}` |
| `POST /api/eval/actors` | Public only when `EVAL_ACTORS_ENABLED=true` | Creates up to 500 actors per category; disabled mode returns 404 |
| `GET /api/dispatch/status` | Public | Aggregate dispatch, surge, batching, and rate-limit status |
| `GET /health` | Public | Liveness response; dependency health indicators are disabled |
| `GET /docs` | Public | Swagger UI |

Order responses include `id`, `status`, and integer `total`. Orders in a dispatch batch also include nullable `batch_id`, which points to the first order in that batch. All API errors use `timestamp`, `status`, `error`, `message`, `path`, and `validationErrors`.

### Payment webhook signature

The webhook body is `{"id":"event-id","type":"payment.succeeded","data":{"order_id":"uuid","amount":100}}`. Sign the exact UTF-8 request bytes using HMAC-SHA256 with `PAYMENT_WEBHOOK_SECRET` and the message `<unix-seconds>.<raw-body>`. Send the header as `X-Signature: t=<unix-seconds>,v1=<64-hex-digest>`. Timestamps must be within five minutes. Replayed event IDs, mismatched amounts, and cancelled orders are rejected.

### SSE tracking

Connect with the owning customer's JWT:

```sh
curl -N -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/orders/ORDER_UUID/track
```

The initial `snapshot` includes order status, assignment, delivery location, and ETA. Later event names are `status`, `assignment`, `location`, and `eta`. A different customer's token receives 403. SSE connections are kept in process memory, so this implementation requires one app instance for delivery.

## Tests and load simulator

From `backend/`, run `mvn clean verify` (uses Testcontainers). With the local app running and `EVAL_ACTORS_ENABLED=true`, run `python simulator/tomato_simulator.py http://localhost:8080` from the repository root.

## Deployment notes

Render Web Service with Docker, root directory `backend`, health check `/health`. Flyway creates the schema and enables PostGIS. Dispatch retries stop 15 minutes after READY, and a rider ping or a freed slot wakes them. ETA uses straight-line distance, not road routing.

## Bonus features

Rate limiting allows 120 requests per minute per client IP across login, registration, and support. This sends 200 login attempts, 20 at a time; expect 401 responses followed by 429:

```sh
curl -s -o /dev/null -w "%{http_code} " --parallel --parallel-max 20 \
  -H 'Content-Type: application/json' \
  -d '{"email":"missing@example.test","password":"wrong-password"}' \
  "https://tomato-live-3kfl.onrender.com/api/auth/login?n=[1-200]"
```

Batching prefers a nearby rider who already holds a READY, unpicked order from the same restaurant and has free capacity. The second order includes the first order's ID as `batch_id`. Surge compares READY unassigned orders with online riders who have free capacity. Above `DISPATCH_SURGE_THRESHOLD`, dispatch searches the widest radius first, halves the re-offer cooldown, and serves the oldest waiting order first. `DISPATCH_BATCHING_ENABLED` and `DISPATCH_SURGE_ENABLED` switch batching and surge behavior off independently. `GET /api/dispatch/status` is public and returns aggregate counts and switch values without personal data.

## Known limitations

- The free Render plan has 0.1 CPU and is slow under heavy load.
- SSE connections are held in memory on one app instance.
- Redis rider positions are lost when Redis restarts.
- Rate-limit counters are held in each app process and reset on restart.
- The rate limiter trusts the first `X-Forwarded-For` address, which a client can fake.
- Public registration cannot create an admin; startup provisioning requires both `ADMIN_EMAIL` and `ADMIN_PASSWORD`.

## Next improvements

These are not implemented yet:

- Run on a larger server and load-test the live deployment.
- Share SSE events between instances through RabbitMQ or Redis pub/sub.
- Trust only the proxy-added client address for rate limiting, and share the counters in Redis.
- Use road routing and traffic data for a better ETA.
- Split rider positions by city or area as traffic grows.
- Add an admin management workflow, and an operations view of delay reasons.
- Add metrics and alerts for assignment time and queue backlog.

## AI usage log

| Tool | Used for |
|---|---|
| Codex | Writing code, tests and documentation from my prompts, and fixing errors |
| Claude | Planning, design guidance, prompts, review of reports and documentation |
| Gemini (inside the app) | Wording of customer support answers from order tools |

Checks: automated tests, a local load simulator and a live smoke test. This is not an independent security review.
