-- Card payments taken through Stripe Checkout.
--
-- One row per checkout started. It is what ties a Stripe payment to the
-- payment recorded here, which is what the reconciliation report matches on.

ALTER TABLE payment DROP CONSTRAINT payment_method_valid;
ALTER TABLE payment ADD CONSTRAINT payment_method_valid
    CHECK (method IN ('ach', 'wire', 'check', 'card', 'cash', 'other', 'stripe'));

CREATE TABLE stripe_payment (
    id                  BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    client_id           BIGINT      NOT NULL REFERENCES client (id) ON DELETE CASCADE,
    -- Null for a payment on account.
    invoice_id          BIGINT      REFERENCES invoice (id) ON DELETE SET NULL,
    amount_cents        BIGINT      NOT NULL,
    -- Stripe's ids. The session exists from the start; the payment intent
    -- is known once the card has been charged.
    checkout_session_id TEXT        UNIQUE,
    payment_intent_id   TEXT        UNIQUE,
    url                 TEXT,
    -- created: link issued, not paid yet. paid: charged and recorded here.
    -- expired: the link lapsed unpaid. failed: Stripe would not create it.
    status              TEXT        NOT NULL DEFAULT 'created',
    -- The payment row written when the charge succeeded.
    payment_id          BIGINT      REFERENCES payment (id) ON DELETE SET NULL,
    -- portal: the client started it. admin: staff made a link to send.
    origin              TEXT        NOT NULL,
    created_by          BIGINT      REFERENCES app_user (id) ON DELETE SET NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    paid_at             TIMESTAMPTZ,
    CONSTRAINT stripe_payment_amount_positive CHECK (amount_cents > 0),
    CONSTRAINT stripe_payment_status_valid
        CHECK (status IN ('created', 'paid', 'expired', 'failed')),
    CONSTRAINT stripe_payment_origin_valid CHECK (origin IN ('portal', 'admin'))
);

CREATE INDEX stripe_payment_client_idx ON stripe_payment (client_id, created_at DESC);
CREATE INDEX stripe_payment_paid_idx ON stripe_payment (paid_at);
