# Tomato Live

Tomato Live is a Spring Boot API for ordering, signed payment notifications, rider dispatch, live tracking, and order support. PostgreSQL/PostGIS is authoritative for orders and dispatch; Redis stores rider presence; RabbitMQ carries dispatch jobs. The API is documented in Swagger UI at `/docs`.

## Requirements

- Java 21 or later. Maven compiles with `--release 21`.
- Docker Desktop with Compose for PostgreSQL/PostGIS, Redis, RabbitMQ, and Testcontainers.
- Python 3 for the standard-library simulator.

## Local setup

From the repository root, copy `.env.example` to `.env` and set a strong `JWT_SECRET` and a Gemini API key in `GEMINI_API_KEY` if AI support should call Gemini. Keep `.env` private. `GEMINI_MODEL` defaults to `gemini-3.8-flash`.

Start the project dependencies:

```powershell
docker compose up -d
```

To load the local environment variables into the current PowerShell process without displaying them, run:

```powershell
Get-Content .env | ForEach-Object {
  if ($_ -match '^\s*([^#=\s]+)\s*=(.*)$') {
    [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2].Trim(), 'Process')
  }
}
```

Start the backend from `backend/`:

```powershell
mvn spring-boot:run
```

The default database URL uses `localhost:5433`; Compose maps that to container port 5432. Check `GET http://localhost:8080/health` and open `http://localhost:8080/docs`.

## Environment variables

| Variable | Purpose | Local default |
|---|---|---|
| `DATABASE_URL` | JDBC local URL or Neon `postgresql://` URL (converted to JDBC with `sslmode=require`) | `jdbc:postgresql://localhost:5433/tomato_live` |
| `DATABASE_USERNAME`, `DATABASE_PASSWORD` | Local Compose credentials; Neon credentials can come from its URL | `tomato`, `tomato` |
| `REDIS_URL` | Redis or TLS Redis connection URL | `redis://localhost:6379` |
| `REDIS_HOST`, `REDIS_PORT` | Local Redis fallback | `localhost`, `6379` |
| `RABBITMQ_URL` | CloudAMQP `amqps://` URL | `amqp://guest:guest@localhost:5672/` |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` | Local RabbitMQ fallback | `localhost`, `5672`, `guest`, `guest` |
| `JWT_SECRET` | JWT signing key | Set in `.env` |
| `PAYMENT_WEBHOOK_SECRET` | HMAC key for payment callbacks | Placeholder in `.env.example` |
| `EVAL_ACTORS_ENABLED` | Enables `/api/eval/actors` | `false` |
| `GEMINI_API_KEY` | Gemini Developer API key | Empty in `.env.example` |
| `PORT` | HTTP port supplied by Render | `8080` |
| `GEMINI_MODEL` | Gemini model ID | `gemini-3.8-flash` |
| `ETA_ROAD_FACTOR`, `ETA_SPEED_KM_PER_HOUR`, `ETA_PREP_MINUTES` | ETA assumptions | `1.3`, `25`, `15` |
| `DISPATCH_RADIUS_KM` | Search radii | `3,5,8` |
| `RIDER_OFFLINE_SECONDS` | Rider presence timeout | `60` |
| `OFFER_TIMEOUT_SECONDS` | Offer lifetime | `30` |
| `RIDER_REOFFER_COOLDOWN_SECONDS` | Same rider/order cooldown | `120` |
| `RATE_LIMIT_REQUESTS_PER_MINUTE` | Requests allowed per minute per client IP on login, registration, and support | `120` |
| `RATE_LIMIT_WINDOW_SECONDS` | Rate limit window length in seconds | `60` |
| `SUPPORT_MODEL_TIMEOUT_SECONDS` | Gemini support call deadline before data-based template fallback | `8` |
| `DISPATCH_SURGE_ENABLED` | Enables surge-aware radius and oldest-order selection | `true` |
| `DISPATCH_SURGE_THRESHOLD` | Surge level threshold for widest-radius search | `1.0` |
| `DISPATCH_BATCHING_ENABLED` | Prefers a same-restaurant rider with capacity | `true` |

## API use

Register an account and log in. Public registration supports `CUSTOMER`, `RESTAURANT`, or `RIDER`; it cannot create an admin. Login returns a 24-hour JWT.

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

### Rate limiting

`POST /api/auth/login`, `POST /api/auth/register`, and `POST /api/support/ask` share a limit of 120 requests per minute per client IP by default. Set `RATE_LIMIT_REQUESTS_PER_MINUTE` and `RATE_LIMIT_WINDOW_SECONDS` to change the limit. A rejected request returns HTTP 429 in the common error format. Orders, rider locations, offers, eval actors, and tracking are not rate limited. Behind a proxy, the app uses the first address in `X-Forwarded-For`, or the connection address when that header is absent.

This loop sends login attempts until it receives the rate limit response, then prints the HTTP status and common error body:

```sh
for i in $(seq 1 121); do
  status=$(curl -sS -o /tmp/tomato-rate-limit.json -w '%{http_code}' \
    -H 'Content-Type: application/json' \
    -d '{"email":"missing@example.test","password":"wrong-password"}' \
    http://localhost:8080/api/auth/login)
  if [ "$status" = "429" ]; then
    printf 'HTTP %s\n' "$status"
    cat /tmp/tomato-rate-limit.json
    break
  fi
done
```

### Payment webhook signature

The webhook body is `{"id":"event-id","type":"payment.succeeded","data":{"order_id":"uuid","amount":100}}`. Sign the exact UTF-8 request bytes using HMAC-SHA256 with `PAYMENT_WEBHOOK_SECRET` and the message `<unix-seconds>.<raw-body>`. Send the header as `X-Signature: t=<unix-seconds>,v1=<64-hex-digest>`. Timestamps must be within five minutes. Replayed event IDs, mismatched amounts, and cancelled orders are rejected.

### SSE tracking

Connect with the owning customer's JWT:

```sh
curl -N -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/orders/ORDER_UUID/track
```

The initial `snapshot` includes order status, assignment, delivery location, and ETA. Later event names are `status`, `assignment`, `location`, and `eta`. A different customer's token receives 403. SSE connections are kept in process memory, so this implementation requires one app instance for delivery.

## Tests

Run the complete integration and unit suite from `backend/`:

```powershell
mvn clean verify
```

Tests use Testcontainers with PostGIS, Redis, and RabbitMQ. Gemini calls are disabled for tests; support fallback and Java delay classification are tested without the external API.

## Load simulator

Start Compose and the app with `EVAL_ACTORS_ENABLED=true`. Load the payment webhook secret into the current process from `.env`, then run this from the repository root:

```powershell
python simulator/tomato_simulator.py http://localhost:8080
```

Defaults are 100 riders, 300 orders spread across 120 seconds, rider capacity 2, and a 40-second drain period. Rider pings run every five seconds with their initial requests staggered; riders poll offers every 15 seconds, below the 30-second offer timeout. Some accept offers, some reject, and some leave offers to expire. The simulator checks invariants with `psql` inside the Compose PostgreSQL container, not from its in-memory results. It exits nonzero for request failures or any invariant violation. Counts can be adjusted with `--riders`, `--orders`, `--duration`, `--drain`, and `--capacity`.

For the constrained local run, build the image from `backend/` and attach the app to the Compose network with a 512 MB memory limit and 0.5 CPU. The PostgreSQL URL inside the container must use `postgres:5432`; Redis and RabbitMQ hosts must be `redis` and `rabbitmq`.

## Render deployment

Create a Render **Web Service** with the repository's Docker runtime, set **Root Directory** to `backend`, leave the Dockerfile path as `Dockerfile`, and set the health check path to `/health`. The Dockerfile builds the jar in a Maven/Java 25 stage and runs it on Java 21. It sets a 320 MB heap, Serial GC, two compiler threads, and level-one JIT compilation for a 512 MB instance. Render supplies `PORT`; the application binds to it. `/health` is a database-independent liveness endpoint.

Create a Neon database with PostGIS, a CloudAMQP instance, and a Render Key Value instance. Set these service environment variables in Render; use the exact connection URLs each provider supplies:

| Variable | Render value |
|---|---|
| `DATABASE_URL` | Neon `postgresql://USER:PASSWORD@HOST/DB` URL. The application converts it to JDBC and enforces `sslmode=require`. |
| `RABBITMQ_URL` | CloudAMQP `amqps://...` connection URL. |
| `REDIS_URL` | Render Key Value connection URL (`redis://` or TLS `rediss://`, as supplied). |
| `JWT_SECRET` | Random secret with at least 32 bytes. |
| `PAYMENT_WEBHOOK_SECRET` | The payment provider's webhook HMAC secret. |
| `EVAL_ACTORS_ENABLED` | `false` in deployment. |
| `GEMINI_API_KEY` | Optional; omit or leave empty to use the support template. |

Spring uses one RabbitMQ connection with a small channel cache, one listener by default and at most two consumers, below CloudAMQP's 20-connection free limit. Normal dispatch retries stop 15 minutes after READY; a rider location ping or a released offer slot wakes stopped orders. The retry schedule and offer timeout are delayed RabbitMQ messages, so idle retry scheduling does not poll PostgreSQL. CloudAMQP's free message quota can still be exceeded by sustained dispatch volume; monitor usage before relying on the free plan.

Flyway installs PostGIS with `CREATE EXTENSION IF NOT EXISTS postgis` before applying the schema. Neon supports this extension. If the Neon role cannot create extensions, run `CREATE EXTENSION IF NOT EXISTS postgis;` once in the Neon SQL Editor using the target database owner, then redeploy. No other manual migration step is expected.

The backend uses a single in-memory SSE hub, so multiple Render instances do not share SSE subscribers. ETA is straight-line distance rather than road routing. With provider failures or overload, support returns a template from database facts. Order/payment amounts are integer units; currency denomination is not specified by the project contract.

## Live deployment

The live service is at <https://tomato-live-3kfl.onrender.com>. Check [health](https://tomato-live-3kfl.onrender.com/health) for liveness and open [API docs](https://tomato-live-3kfl.onrender.com/docs) for endpoint contracts. The smoke test requires `EVAL_ACTORS_ENABLED` and `PAYMENT_WEBHOOK_SECRET` to be configured in the deployment environment. Keep their values private.

Use the owning customer's JWT to follow an order over SSE:

```sh
curl -N -H "Authorization: Bearer $TOKEN" \
  https://tomato-live-3kfl.onrender.com/api/orders/ORDER_UUID/track
```

## Bonus features

Rate limiting defaults to 120 requests per minute per client IP across login, registration, and support. Change it with `RATE_LIMIT_REQUESTS_PER_MINUTE` and `RATE_LIMIT_WINDOW_SECONDS`. The following loop sends login requests until it prints a 429 response:

```sh
for i in $(seq 1 121); do
  status=$(curl -sS -o /tmp/tomato-rate-limit.json -w '%{http_code}' \
    -H 'Content-Type: application/json' \
    -d '{"email":"missing@example.test","password":"wrong-password"}' \
    https://tomato-live-3kfl.onrender.com/api/auth/login)
  if [ "$status" = "429" ]; then
    printf 'HTTP %s\n' "$status"
    cat /tmp/tomato-rate-limit.json
    break
  fi
done
```

Batching prefers a nearby rider who already holds a READY, unpicked order from the same restaurant and has free capacity. The second order includes the first order's ID as `batch_id`. Surge compares READY unassigned orders with online riders who have free capacity. Above `DISPATCH_SURGE_THRESHOLD`, dispatch searches the widest radius first, halves the re-offer cooldown, and serves the oldest waiting order first. `DISPATCH_BATCHING_ENABLED` and `DISPATCH_SURGE_ENABLED` switch batching and surge behavior off independently. `GET /api/dispatch/status` is public and returns aggregate counts and switch values without personal data.

## Known limitations

- The free Render plan has 0.1 CPU and is slow under heavy load.
- SSE connections are held in memory on one app instance.
- Redis rider positions are lost when Redis restarts.
- Rate-limit counters are held in each app process and reset on restart.

## How AI was used

AI assistance was used to draft implementation and documentation and to help inspect errors from builds and live requests. Tests and real requests were run locally; this is not an independent security or production-readiness review. Gemini is not called by automated tests. A real support call can fail due to provider availability, in which case the API uses its tested template fallback.
