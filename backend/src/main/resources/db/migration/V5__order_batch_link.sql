ALTER TABLE orders
    ADD COLUMN batch_id UUID REFERENCES orders(id);

CREATE INDEX orders_batch_id_idx ON orders (batch_id) WHERE batch_id IS NOT NULL;
