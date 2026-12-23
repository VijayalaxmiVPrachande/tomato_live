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
| `DATABASE_URL` | JDBC URL | `jdbc:postgresql://localhost:5433/tomato_live` |
| `DATABASE_NAME`, `DATABASE_USERNAME`, `DATABASE_PASSWORD` | Compose database setup | `tomato_live`, `tomato`, `tomato` |
| `REDIS_HOST`, `REDIS_PORT` | Redis connection | `localhost`, `6379` |
| `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` | RabbitMQ connection | `localhost`, `5672`, `guest`, `guest` |
| `JWT_SECRET` | JWT signing key | Set in `.env` |
| `PAYMENT_WEBHOOK_SECRET` | HMAC key for payment callbacks | Local example value in `.env.example` |
| `EVAL_ACTORS_ENABLED` | Enables `/api/eval/actors` | `false` |
| `GEMINI_API_KEY` | Gemini Developer API key | Empty in `.env.example` |
| `GEMINI_MODEL` | Gemini model ID | `gemini-3.8-flash` |
| `ETA_ROAD_FACTOR`, `ETA_SPEED_KM_PER_HOUR`, `ETA_PREP_MINUTES` | ETA assumptions | `1.3`, `25`, `15` |
| `DISPATCH_RADIUS_KM` | Search radii | `3,5,8` |
| `RIDER_OFFLINE_SECONDS` | Rider presence timeout | `60` |
| `OFFER_TIMEOUT_SECONDS` | Offer lifetime | `30` |
| `RIDER_REOFFER_COOLDOWN_SECONDS` | Same rider/order cooldown | `120` |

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
| `GET /health` | Public | Liveness response; dependency health indicators are disabled |
| `GET /docs` | Public | Swagger UI |

Order responses include `id`, `status`, and integer `total`. All API errors use `timestamp`, `status`, `error`, `message`, `path`, and `validationErrors`.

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

## Deployment and limits

The intended free-tier deployment uses a Docker app on Render, PostGIS PostgreSQL on Neon, and RabbitMQ on CloudAMQP with Redis-compatible storage on Render. Deployment is not configured here; verify current free-tier limits before choosing plans. The backend uses a single in-memory SSE hub, straight-line ETA rather than road routing, and Redis presence only. With provider failures or overload, support returns a template from database facts. Order/payment amounts are integer units; currency denomination is not specified by the project contract.

## How AI was used

AI assistance was used to draft implementation and documentation and to help inspect errors from builds and live requests. Tests and real requests were run locally; this is not an independent security or production-readiness review. Gemini is not called by automated tests. A real support call can fail due to provider availability, in which case the API uses its tested template fallback.
