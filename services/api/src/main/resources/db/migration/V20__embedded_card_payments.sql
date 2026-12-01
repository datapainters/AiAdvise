-- Card payments are now taken on our own pay page rather than a page hosted
-- by the processor. Each payment gets a private token: the address of its
-- pay page, and the only thing a payer needs.

ALTER TABLE stripe_payment ADD COLUMN token TEXT UNIQUE;
