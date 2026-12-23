CREATE TABLE orders (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES users(id),
    restaurant_id UUID NOT NULL REFERENCES restaurants(id),
    assigned_rider_id UUID REFERENCES riders(id),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    total BIGINT NOT NULL CHECK (total >= 0),
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash CHAR(64) NOT NULL,
    delivery_location GEOGRAPHY(Point, 4326) NOT NULL,
    paid_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT orders_customer_idempotency_unique UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX orders_customer_created_idx ON orders (customer_id, created_at DESC);
CREATE INDEX orders_restaurant_created_idx ON orders (restaurant_id, created_at DESC);
CREATE INDEX orders_delivery_location_gix ON orders USING GIST (delivery_location);

CREATE TABLE order_items (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    item_number SMALLINT NOT NULL CHECK (item_number >= 0),
    name VARCHAR(200) NOT NULL,
    qty INTEGER NOT NULL CHECK (qty > 0),
    price BIGINT NOT NULL CHECK (price >= 0),
    CONSTRAINT order_items_order_position_unique UNIQUE (order_id, item_number)
);

CREATE TABLE order_status_history (
    id BIGSERIAL PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    previous_status VARCHAR(20),
    new_status VARCHAR(20) NOT NULL,
    actor_id UUID NOT NULL REFERENCES users(id),
    actor_role VARCHAR(20) NOT NULL,
    changed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX order_status_history_order_time_idx ON order_status_history (order_id, changed_at);

-- This minimal offer ledger supports exact-once load release on cancellation.
-- Dispatch creation, expiry, selection, and acceptance are implemented in Module 5.
CREATE TABLE offers (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id UUID NOT NULL REFERENCES riders(id),
    status VARCHAR(20) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED', 'EXPIRED', 'CANCELLED', 'COMPLETED')),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX offers_one_active_per_order_idx ON offers (order_id) WHERE status IN ('PENDING', 'ACCEPTED');
CREATE INDEX offers_order_status_idx ON offers (order_id, status);

CREATE TABLE payment_events (
    event_id VARCHAR(200) PRIMARY KEY,
    event_type VARCHAR(100) NOT NULL,
    order_id UUID NOT NULL REFERENCES orders(id),
    amount BIGINT NOT NULL CHECK (amount >= 0),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
