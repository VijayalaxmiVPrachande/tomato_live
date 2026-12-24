ALTER TABLE dispatch_outbox
    ADD COLUMN wake_requested BOOLEAN NOT NULL DEFAULT FALSE;
