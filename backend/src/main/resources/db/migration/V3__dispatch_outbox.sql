ALTER TABLE orders
    ADD COLUMN dispatch_attempt INTEGER NOT NULL DEFAULT 0 CHECK (dispatch_attempt >= 0);

CREATE TABLE dispatch_outbox (
    id UUID PRIMARY KEY,
    event_type VARCHAR(30) NOT NULL CHECK (event_type IN ('DISPATCH_ORDER', 'OFFER_TIMEOUT')),
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    offer_id UUID REFERENCES offers(id) ON DELETE CASCADE,
    attempt INTEGER NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ,
    publish_attempts INTEGER NOT NULL DEFAULT 0 CHECK (publish_attempts >= 0),
    next_publish_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error TEXT,
    CONSTRAINT dispatch_outbox_timeout_offer CHECK (
        (event_type = 'OFFER_TIMEOUT' AND offer_id IS NOT NULL) OR
        (event_type = 'DISPATCH_ORDER' AND offer_id IS NULL)
    )
);
CREATE INDEX dispatch_outbox_unpublished_idx ON dispatch_outbox (next_publish_at, created_at)
    WHERE published_at IS NULL;
CREATE INDEX offers_recent_rider_idx ON offers (order_id, rider_id, created_at DESC);
