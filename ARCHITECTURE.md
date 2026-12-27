# Architecture decisions

## Confirmed decisions

- Rider IDs and restaurant actor IDs are their user IDs.
- Order idempotency key and request hash are columns on `orders`; there is no separate payments table. Payment state is represented by `orders.paid_at` and unique `payment_events` records.
- Orders start `PLACED` and unpaid. Only the payment webhook marks an order paid. Item prices come from the create-order request. Money is a whole number in the same unit for orders and webhook amounts.
- Restaurant and delivery locations use PostGIS.
- Accepting an offer assigns its rider; the order remains `READY` until pickup. Cancellation before pickup cancels the offer and releases its reserved slot once.
- Rider selection sorts by distance, then lowest active load, then rider ID. A rider is not offered the same order again within two minutes. Dispatch searches radii of 3, 5, then 8 km. A READY, unassigned order retries after 5, 10, and 20 seconds, then every 30 seconds.
- Failed outbox publication retries with backoff only while unpublished rows exist. The publisher checks for pending rows at startup.
- Registration accepts email, password, and role. Login accepts email and password and returns a JWT valid for 24 hours. Emails are lowercase and unique. There are no refresh tokens. Public registration cannot create an admin.
- Evaluation actor counts are 0 through 500 inclusive; invalid input returns 400.

## Module 1 implementation choices

- PostgreSQL is the source of truth for users and actor records. Module 1 provisions actor identity and location storage; later modules add order, offer, event, and outbox tables through Flyway migrations.
- Spring Security stores BCrypt password hashes. JWT signing uses an environment-provided secret; tokens carry user ID and role claims.
- Evaluation actor creation uses the same user identity table and creates rider/restaurant actor rows as needed. Evaluation restaurants are placed at the requested `near` point.
- Local dependencies are PostgreSQL with PostGIS, Redis, and RabbitMQ in Docker Compose.

## Modules 2 and 3 implementation choices

- Orders use PostgreSQL tables `orders`, `order_items`, and `order_status_history`. Order and delivery coordinates are stored as PostGIS geography points. `orders.total` and item prices use `BIGINT`; totals are computed with overflow checks.
- `orders` stores `idempotency_key` and a SHA-256 hash of the normalized request fields, with a unique `(customer_id, idempotency_key)` constraint. Insert uses `ON CONFLICT DO NOTHING`; a duplicate returns the stored order when the hash matches and returns 409 when it differs. The first request returns 201 and an identical replay returns 200.
- Order transitions lock the order row with `SELECT ... FOR UPDATE`. The service checks actor ownership, role, current state, and payment state before updating status and appending history in one transaction.
- A small `offers` table and active-offer index are created with the order schema so cancellation and delivery can transition an active offer and decrement the rider load in the same transaction. Module 5 adds dispatch creation, selection, expiry, and acceptance behavior.
- `payment_events.event_id` is the primary key. The webhook authenticates the exact request bytes with HMAC-SHA256 and a constant-time comparison; it checks a five-minute timestamp window before parsing. It locks the order, verifies the amount and cancellation state, inserts the event, and sets `paid_at` in one transaction.
- Webhook invalid signatures and stale timestamps return 401; malformed/unsupported signed event bodies return 400; duplicate events, amount mismatches, and cancelled orders return 409. Missing restaurants return 404. These response details fill gaps where the brief specifies rejection but not a status.

## Module 1 security test coverage

- Integration tests cover wrong password, unknown email, malformed or missing auth fields, tampered JWTs, expired JWTs, public admin registration, duplicate lowercase-normalized email, and common 401/403 error bodies.
- Spring Boot's generated in-memory `UserDetailsService` configuration is excluded; auth uses only the JWT filter and the application's user table.

## Dispatch concurrency design

The READY transition and outbox insert share one PostgreSQL transaction. A publisher sends committed outbox entries to durable RabbitMQ queues with publisher confirms and retries unpublished entries with backoff. Consumers are idempotent. A worker uses Redis positions to find online candidates, then PostgreSQL to enforce business invariants. It locks the order before the rider, uses a conditional capacity increment, and inserts an offer protected by a partial unique index allowing only one PENDING or ACCEPTED offer per order. Acceptance is a conditional update requiring the correct rider and an unexpired PENDING offer. Terminal offer transitions release capacity only when the transition updated a row. This makes competing workers, accepts, and release paths converge on one database state.

## Modules 4 and 5 implementation

### Rider locations and online status

- A rider location ping verifies the JWT role is `RIDER` and its user ID matches the path ID. Coordinates are validated before storage.
- Redis stores longitude/latitude in the `riders:positions` GEO set and ping time in the `riders:last-seen` sorted set. Pings do not update PostgreSQL.
- Before dispatch searches, a Redis Lua script removes riders whose last-seen score is at least 60 seconds old from both keys atomically. This avoids deleting a fresh ping that races with offline cleanup.
- Dispatch measures rider distance to the restaurant point. Selection is nearest first; active load and rider UUID break equal-distance ties. The configured radii default to 3, 5, and 8 km.
- A rider/order pair is excluded if an offer was created for that pair in the previous 120 seconds, including terminal offers. This prevents quick repeat offers after a rejection or timeout.

### Dispatch schema and messages

- Existing migrations V1 and V2 are unchanged. V3 adds `orders.dispatch_attempt` and `dispatch_outbox`.
- `dispatch_outbox` records `DISPATCH_ORDER` or `OFFER_TIMEOUT`, order/offer IDs, retry attempt, publish count, next publish time, last error, and confirmation time. A partial index covers unpublished rows.
- Making an order `READY` inserts its first dispatch outbox row in the same transaction. A committed-row event asks the asynchronous publisher to send it; the publisher marks it published only after RabbitMQ confirms it.
- The durable ready and timeout queues dead-letter poison messages to `tomato.dispatch.dlq`. Durable TTL queues carry dispatch retries at 5, 10, 20, then 30 seconds repeatedly, and carry offer timeout messages at 30 seconds. Queue consumers tolerate duplicate messages through the order lock, current attempt check, active-offer index, and conditional updates.
- If publishing fails, the outbox row remains unpublished. A scheduled retry is created only while unpublished rows exist, with exponential delay capped at 30 seconds. Startup checks unpublished rows once. Startup recovery also expires due offers and queues READY, unassigned orders that have no active offer or unpublished dispatch row.

### Offer and capacity transactions

- A dispatch worker locks the order first and ignores it unless it is still READY, unassigned, and at the message's current attempt. It asks Redis for online riders in progressively wider radii and checks PostgreSQL capacity and cooldown rules.
- The worker reserves one capacity slot with `active_load = active_load + 1 WHERE active_load < capacity`, inserts one pending offer, and inserts its timeout outbox row in the same transaction. The existing partial unique index prevents two active offers for one order.
- The offers endpoint returns only pending, unexpired rows with the exact contract shape `{"offers":[{"offer_id":"…","order_id":"…"}]}`.
- Accepting an offer locks the order before the offer update. The conditional update requires the correct rider, pending status, and an expiry later than the database clock. It then sets `orders.assigned_rider_id`; the order remains READY. An expired accept changes the offer to EXPIRED and releases its reservation before the API returns 409.
- Timeout and cancellation also lock the order first. A slot is decremented only after the offer has changed from an active state, so late accepts, timeout messages, and cancellation races cannot release the same reservation twice.

### Assumptions and limits

- “Nearest” means distance from the rider's latest point to the restaurant's PostGIS point, since that is where the rider travels before pickup. Road routing and ETA remain Module 6 concerns.
- The accept response is `{"offer_id":"…","order_id":"…","status":"ACCEPTED"}` because the brief defines the request path and offer-list response but not the accept response body.
- Coordinates are WGS84 longitude/latitude. A missing Redis position or heartbeat makes a rider ineligible until another ping.
- Redis is presence-only; PostgreSQL remains authoritative for rider capacity, offer state, assignment, retry attempt, and recovery. This module does not add a distributed scheduler or SSE work.
- Integration tests use real PostgreSQL/PostGIS, Redis, and RabbitMQ containers. They call dispatch workers concurrently or race HTTP accept and cancel requests, then verify persisted offer state and rider load.

## Remaining assumptions and open questions

- Registration roles are `CUSTOMER`, `RESTAURANT`, and `RIDER`; `ADMIN` is never publicly assignable. If additional roles are needed, define their registration policy before implementation.
- Evaluation actor creation may create zero actors for any category. Maximum request counts are 500 per category; aggregate limits are not specified.
- A JWT secret is supplied in the environment and must meet the signing library's minimum key length. A development fallback is not suitable for deployment.
- Currency and whether the whole-number unit represents major or minor units remain unspecified; the application treats the value as an opaque integer unit.
- Dispatch retry progress is persisted on `orders.dispatch_attempt`; RabbitMQ TTL queues provide the retry delays.
- Restaurant actor records share identity with their owning user. Restaurant profile details beyond location are not yet specified.

## Operational limitations

- SSE connections are held in memory by one application instance; multi-instance delivery needs a shared event distribution layer.
- Rider positions and heartbeats are in Redis; PostgreSQL remains authoritative for offers and rider capacity.
- Java 21 is required by the project. The initial implementation should compile with Maven release 21 and use a Java 21 runtime for verification and deployment.

## Modules 6 and 7 implementation

- `/api/orders/{id}/track` is a customer-owned SSE endpoint. It sends an initial snapshot and then status, assignment, location, and ETA events. An in-memory hub keeps streams and assigned-rider-to-active-order subscriptions; transaction listeners publish status and assignment only after commit. A 15-second scheduled heartbeat touches emitters only and performs no database work. This remains single-instance.
- Rider pings still write position and heartbeat only to Redis. For currently subscribed orders only, the ping is sent to the SSE hub and ETA is refreshed. A stale or absent Redis position makes ETA unavailable.
- ETA uses haversine straight-line distance, the configurable road factor (default 1.3), and configured speed (25 km/h). Before pickup it includes rider-to-restaurant distance, the remaining preparation estimate (15 minutes from ACCEPTED), and restaurant-to-customer distance. After pickup it uses rider-to-customer distance. These defaults are assumptions because the brief specifies no numbers or preparation-time field.
- Support requests first verify order ownership in Java from the authenticated user ID. The five Spring AI tools close over that verified order and customer; no tool accepts an order ID from the model. Java computes the returned delay reason. If Gemini is unavailable or fails, the service returns a template generated from the same order status, ETA, and Java classification.
- Automated tests use no real Gemini calls. The Gemini key and model are configured with `GEMINI_API_KEY` and `GEMINI_MODEL`; `.env.example` contains an empty key placeholder. The local model default is `gemini-3.8-flash`; older configured Gemini 2.0 models are retired.
- The outbox publisher performs a startup snapshot of unpublished rows and schedules the next retry only when that snapshot contains pending work. A retry takes a fresh snapshot while work is known to be pending; an empty snapshot leaves no retry scheduled. Startup recovery for expired offers and READY orders remains a one-time scan, with no recurring database poll.

## Module 8 simulator, API documentation, and final architecture

### Component flow

```mermaid
flowchart LR
  C[Customer / restaurant / rider clients] --> API[Spring Boot API]
  API --> PG[(PostgreSQL + PostGIS)]
  API --> R[(Redis rider positions)]
  API --> Q[RabbitMQ]
  Q --> W[Dispatch worker]
  W --> R
  W --> PG
  API --> SSE[In-memory SSE hub]
  API --> G[Gemini via Spring AI]
  G -. tool calls scoped to verified order .-> API
```

### Database schema

- `users`: identity, lowercase unique email, password hash, role.
- `restaurants`: actor user ID and PostGIS restaurant point.
- `riders`: actor user ID, capacity, and `active_load` with capacity checks. Last position and heartbeat are Redis-only.
- `orders`: customer, restaurant, assigned rider, status, integer total, request idempotency key and hash, PostGIS delivery point, `paid_at`, dispatch attempt, and timestamps.
- `order_items`: ordered item number, name, quantity, and integer request price.
- `order_status_history`: previous/new state, actor ID/role, and change time.
- `payment_events`: unique event ID, event type, order, amount, and receive time.
- `offers`: order/rider pair, state, expiry, and timestamps. A partial unique index allows at most one PENDING or ACCEPTED offer per order.
- `dispatch_outbox`: dispatch or timeout message, retry attempt, publish counters, next publish time, error, and confirmation time. A partial index covers unpublished rows.

Redis stores positions in a GEO set and last-seen time in a sorted set. RabbitMQ has durable ready/timeout/delay queues and a dead-letter queue. There is no separate payment table.

### Dispatch and state guarantees

The restaurant moves an order through ACCEPTED and READY after the webhook records payment. READY and its outbox message commit together. The publisher snapshots unpublished rows and only schedules a retry while that snapshot shows work. RabbitMQ invokes a worker that locks the order, finds online candidates by distance, load, then rider UUID, reserves capacity conditionally, and creates the pending offer and timeout message. Accept/reject/timeout/cancel transitions release capacity only when one active offer row actually changes state. Accept and reject check the pending state and expiry against PostgreSQL time. A late accept is rejected and cannot reserve or release twice.

`POST /api/riders/{id}/offers/{offerId}/reject` was added for the Module 8 simulator requirement. It uses the existing rider authentication and offer ownership rules. Rejection releases the current reservation and queues the next dispatch attempt.

### Simulator and database checks

`simulator/tomato_simulator.py` uses Python's standard library and API calls. It defaults to 100 riders, 300 customers/orders over 120 seconds, two rider slots per rider, five-second pings, and a 40-second drain window. Some riders accept, reject, or leave offers pending. It then invokes `psql` inside the project Compose PostgreSQL service to count persisted assigned/unassigned orders, multiple active offers per order, riders over capacity, and accepted offers whose update time exceeds expiry. It exits nonzero if request failures or invariant violations occur. This result is sourced from PostgreSQL, not the Python-side counters.

### Final assumptions and limits

- The simulator uses one evaluation restaurant and one evaluation customer per requested order. Its values represent integer currency units without a specified denomination.
- Assignment time is approximated from order creation to the accepted offer's `updated_at`, because the schema has no dedicated `assigned_at` column.
- The order offer reject route is an additive endpoint; no existing required path or request body was changed.
- Assignment retries are asynchronous and RabbitMQ ordering is not a global order guarantee. The database indexes, conditional updates, transaction locks, and unique constraints are the correctness boundary.
- SSE is in-memory and single-instance. ETA uses straight-line distance and configured estimates, not a road network or traffic feed.
- Simulator throughput under 512 MB/0.5 CPU is a local measurement, not proof of a hosted free-tier service limit or a 50,000-order/day production capacity.
- Gemini can be overloaded or unavailable. The support endpoint falls back to a template based on PostgreSQL and Redis facts; automated tests never call Gemini.
- Modules 1–8 were built and tested locally; deployment is described below.

## Later additions (these replace older notes above)

- Batching: a nearby rider already holding an unpicked order from the same restaurant is preferred, within capacity. The second order gets `batch_id` (migration V5).
- Surge: when waiting orders per free rider pass the threshold, dispatch searches the widest radius, halves the re-offer cooldown and serves the oldest dispatchable order first. An advisory lock serializes dispatch while surge is enabled.
- Retries: normal dispatch retries stop 15 minutes after READY; a rider location ping or a freed slot wakes stopped orders.
- Rate limiting: login, registration and support share a limit of 120 requests per minute per client. Counters are held in memory.
- Deployment: Render (Docker) with Neon PostgreSQL, Render Key Value and CloudAMQP.

## Trade-offs

| Choice | Benefit | Cost |
|---|---|---|
| One deployable app | Simple to deploy and debug | Parts cannot scale separately |
| PostgreSQL enforces dispatch rules | Correct under concurrency | More database work per assignment |
| Redis for rider positions | Frequent writes stay out of PostgreSQL | Positions are lost if Redis restarts |
| RabbitMQ with an outbox | Dispatch jobs survive publish failures | Extra service and message quota |
| SSE for tracking | Simple one-way updates | Held in memory on one instance |
| Surge advisory lock | Oldest order can be served first | Dispatch runs one at a time while surge is enabled |
| Free hosting | No cost | Slow under heavy load |