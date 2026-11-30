package com.advisory.api.billing;

import com.advisory.api.billing.BillingService.InvoiceView;
import com.advisory.api.billing.StripeClient.BalanceLine;
import com.advisory.api.billing.StripeClient.Session;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Card payments through Stripe Checkout, and the report that balances
 * Stripe's ledger against the payments recorded here.
 *
 * <p>A payment is recorded exactly once, whichever of three routes notices
 * it first: Stripe's webhook, the customer landing back on the site, or
 * staff pressing Sync on the reconciliation report. All three end in
 * {@link #settle(String)}, which locks the checkout's row before deciding.
 */
@Service
public class StripeService {

    private static final Logger log = LoggerFactory.getLogger(StripeService.class);

    private final StripeClient stripe;
    private final BillingService billing;
    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final String appBaseUrl;

    public StripeService(StripeClient stripe, BillingService billing, JdbcClient jdbc,
            TransactionTemplate tx,
            @Value("${APP_BASE_URL:https://ai.datapainters.com}") String appBaseUrl) {
        this.stripe = stripe;
        this.billing = billing;
        this.jdbc = jdbc;
        this.tx = tx;
        this.appBaseUrl = appBaseUrl.replaceAll("/+$", "");
    }

    public record Status(boolean enabled, boolean testMode, boolean webhookConfigured) {}

    public Status status() {
        boolean on = stripe.enabled();
        return new Status(on, on && stripe.testMode(), on && stripe.webhookConfigured());
    }

    public boolean enabled() {
        return stripe.enabled();
    }

    /* ------------------------------------------------------------ checkout */

    public record Checkout(Long id, String url, long amountCents, String invoiceNumber) {}

    /**
     * Starts a card payment.
     *
     * @param invoiceId the invoice to pay in full, or null to pay on account
     * @param amountCents required on account; ignored for an invoice, which
     *     is always paid at its current balance
     */
    public Checkout start(Long clientId, Long invoiceId, Long amountCents, String payerEmail,
            Long userId, String origin) {
        if (!stripe.enabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Card payments are not set up yet");
        }
        BillingService.ClientInfo client = billing.clientInfo(clientId);

        long amount;
        String item;
        String invoiceNumber = null;
        if (invoiceId != null) {
            InvoiceView inv = billing.invoiceById(invoiceId);
            if (!inv.clientId().equals(clientId) || inv.voidedAt() != null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            }
            if (inv.balanceCents() <= 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "That invoice is already paid");
            }
            amount = inv.balanceCents();
            invoiceNumber = inv.number();
            item = "Invoice " + inv.number();
        } else {
            if (amountCents == null || amountCents <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "Enter an amount greater than zero");
            }
            amount = amountCents;
            item = "Payment on account";
        }
        // Stripe will not take a card payment under fifty cents.
        if (amount < 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Card payments must be at least $0.50");
        }

        Long id = jdbc.sql("""
                INSERT INTO stripe_payment (client_id, invoice_id, amount_cents, origin, created_by)
                VALUES (?, ?, ?, ?, ?) RETURNING id
                """).params(clientId, invoiceId, amount, origin, userId)
                .query(Long.class).single();

        Map<String, String> meta = new LinkedHashMap<>();
        meta.put("datapainters_checkout_id", String.valueOf(id));
        meta.put("datapainters_client_id", String.valueOf(clientId));
        meta.put("datapainters_client", client.name());
        if (invoiceNumber != null) {
            meta.put("datapainters_invoice", invoiceNumber);
        }

        Session session;
        try {
            session = stripe.createCheckout(amount, item,
                    item + " - " + client.name(),
                    payerEmail != null ? payerEmail : client.primaryEmail(),
                    // Stripe fills in the session id; the braces are its template.
                    appBaseUrl + "/pay/complete?session={CHECKOUT_SESSION_ID}",
                    appBaseUrl + "/pay/cancelled",
                    String.valueOf(id), meta);
        } catch (StripeClient.StripeException e) {
            jdbc.sql("UPDATE stripe_payment SET status = 'failed' WHERE id = ?").param(id).update();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "The card payment page could not be created: " + e.getMessage());
        }
        jdbc.sql("UPDATE stripe_payment SET checkout_session_id = ?, url = ? WHERE id = ?")
                .params(session.id(), session.url(), id).update();
        log.info("Stripe checkout {} started for client {} ({} cents, {})", id, clientId, amount,
                origin);
        return new Checkout(id, session.url(), amount, invoiceNumber);
    }

    /* -------------------------------------------------------------- settle */

    public record Outcome(String status, long amountCents, String invoiceNumber,
            String clientName) {}

    /**
     * Asks Stripe what became of a checkout and, if it was paid, records the
     * payment. Safe to call any number of times, from anywhere.
     */
    public Outcome settle(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 200) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        Long known = jdbc.sql("SELECT id FROM stripe_payment WHERE checkout_session_id = ?")
                .param(sessionId).query(Long.class).optional().orElse(null);
        if (known == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        // Outside the transaction: a slow call to Stripe should not hold a
        // row lock.
        Session session = stripe.session(sessionId);

        return tx.execute(t -> {
            Map<String, Object> row = jdbc.sql("""
                    SELECT sp.*, c.name AS client_name, i.number AS invoice_number
                    FROM stripe_payment sp
                    JOIN client c ON c.id = sp.client_id
                    LEFT JOIN invoice i ON i.id = sp.invoice_id
                    WHERE sp.id = ? FOR UPDATE OF sp
                    """).param(known).query().singleRow();
            String status = (String) row.get("status");
            long amount = ((Number) row.get("amount_cents")).longValue();
            String invoiceNumber = (String) row.get("invoice_number");
            String clientName = (String) row.get("client_name");

            if ("paid".equals(status)) {
                return new Outcome("paid", amount, invoiceNumber, clientName);
            }
            if (!session.paid()) {
                if (session.expired() && !"expired".equals(status)) {
                    jdbc.sql("UPDATE stripe_payment SET status = 'expired' WHERE id = ?")
                            .param(known).update();
                    return new Outcome("expired", amount, invoiceNumber, clientName);
                }
                return new Outcome("expired".equals(status) ? "expired" : "pending", amount,
                        invoiceNumber, clientName);
            }

            Long clientId = ((Number) row.get("client_id")).longValue();
            Long invoiceId = row.get("invoice_id") == null ? null
                    : ((Number) row.get("invoice_id")).longValue();
            long paid = session.amountTotal() > 0 ? session.amountTotal() : amount;
            String reference = session.paymentIntentId() != null ? session.paymentIntentId()
                    : session.id();
            LocalDate today = billing.today();

            // The invoice may have been paid another way while the card page
            // was open. Money Stripe has taken is never dropped: what the
            // invoice no longer needs goes on account.
            long toInvoice = 0;
            if (invoiceId != null) {
                InvoiceView inv = billing.invoiceById(invoiceId);
                if (inv.voidedAt() == null) {
                    toInvoice = Math.min(paid, Math.max(0, inv.balanceCents()));
                }
            }
            Long paymentId = null;
            if (toInvoice > 0) {
                paymentId = billing.recordPayment(clientId, invoiceId, today, toInvoice, "stripe",
                        reference, "Paid by card through Stripe", null).id();
            }
            if (paid - toInvoice > 0) {
                Long onAccount = billing.recordPayment(clientId, null, today, paid - toInvoice,
                        "stripe", reference,
                        invoiceId == null ? "Paid by card through Stripe"
                                : "Card payment through Stripe beyond the invoice's balance", null)
                        .id();
                if (paymentId == null) {
                    paymentId = onAccount;
                }
            }
            jdbc.sql("""
                    UPDATE stripe_payment
                    SET status = 'paid', payment_intent_id = ?, payment_id = ?, paid_at = now(),
                        amount_cents = ?
                    WHERE id = ?
                    """).params(session.paymentIntentId(), paymentId, paid, known).update();
            log.info("Stripe checkout {} paid: {} cents recorded for client {}", known, paid,
                    clientId);
            return new Outcome("paid", paid, invoiceNumber, clientName);
        });
    }

    /** Handles a verified webhook event. Unknown events are ignored. */
    public void handle(JsonNode event) {
        String type = event.path("type").asText("");
        String sessionId = event.path("data").path("object").path("id").asText(null);
        if (sessionId == null) {
            return;
        }
        switch (type) {
            case "checkout.session.completed", "checkout.session.async_payment_succeeded",
                    "checkout.session.expired" -> {
                try {
                    settle(sessionId);
                } catch (ResponseStatusException e) {
                    // A session this system did not create: someone else's
                    // checkout on the same Stripe account. Not ours to record.
                    log.info("Ignored Stripe event {} for an unknown session", type);
                }
            }
            default -> { }
        }
    }

    /**
     * Checks every checkout still waiting, as a net under the webhook.
     *
     * @return how many were found paid and recorded
     */
    public int syncOpen() {
        List<String> open = jdbc.sql("""
                SELECT checkout_session_id FROM stripe_payment
                WHERE status = 'created' AND checkout_session_id IS NOT NULL
                  AND created_at > now() - interval '7 days'
                ORDER BY id
                """).query(String.class).list();
        int recorded = 0;
        for (String id : open) {
            try {
                if ("paid".equals(settle(id).status())) {
                    recorded++;
                }
            } catch (RuntimeException e) {
                log.warn("Could not check Stripe checkout during sync: {}", e.getMessage());
            }
        }
        return recorded;
    }

    /* ------------------------------------------------------ reconciliation */

    public record Line(Instant at, String type, String stripeId, String paymentIntentId,
            long grossCents, long feeCents, long netCents, String clientName,
            String invoiceNumber, Long paymentId, Long recordedCents, String state,
            String note) {}

    public record Totals(long chargesCents, long refundsCents, long feesCents, long netCents,
            long payoutsCents, long otherCents, long recordedCents, long differenceCents,
            int matched, int unmatchedStripe, int unmatchedRecorded) {}

    public record Reconciliation(String month, Instant from, Instant to, boolean enabled,
            boolean testMode, Totals totals, List<Line> lines, String error) {}

    /**
     * Stripe's ledger for a calendar month (UTC, as Stripe reports it) beside
     * the card payments recorded here for the same month, matched on the
     * payment intent.
     */
    public Reconciliation reconcile(YearMonth month) {
        Instant from = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        Instant to = month.plusMonths(1).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        if (!stripe.enabled()) {
            return new Reconciliation(month.toString(), from, to, false, false,
                    new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), List.of(), null);
        }

        record Recorded(Long checkoutId, String intent, long cents, Long paymentId,
                String client, String invoice, Instant paidAt, boolean voided) {}

        // Everything this system has ever recorded through Stripe, keyed on
        // the intent: a charge at the very end of one month can be recorded
        // in the first minute of the next, and should still match.
        Map<String, Recorded> byIntent = new LinkedHashMap<>();
        List<Recorded> inMonth = new ArrayList<>();
        jdbc.sql("""
                SELECT sp.id, sp.payment_intent_id, sp.amount_cents, sp.payment_id, sp.paid_at,
                       c.name AS client_name, i.number AS invoice_number,
                       (p.voided_at IS NOT NULL) AS voided
                FROM stripe_payment sp
                JOIN client c ON c.id = sp.client_id
                LEFT JOIN invoice i ON i.id = sp.invoice_id
                LEFT JOIN payment p ON p.id = sp.payment_id
                WHERE sp.status = 'paid'
                """).query((rs, n) -> new Recorded(rs.getLong("id"),
                        rs.getString("payment_intent_id"), rs.getLong("amount_cents"),
                        rs.getObject("payment_id") == null ? null : rs.getLong("payment_id"),
                        rs.getString("client_name"), rs.getString("invoice_number"),
                        rs.getTimestamp("paid_at") == null ? null
                                : rs.getTimestamp("paid_at").toInstant(),
                        rs.getBoolean("voided")))
                .list().forEach(r -> {
                    if (r.intent() != null) {
                        byIntent.put(r.intent(), r);
                    }
                    if (r.paidAt() != null && !r.paidAt().isBefore(from) && r.paidAt().isBefore(to)) {
                        inMonth.add(r);
                    }
                });

        List<BalanceLine> ledger;
        try {
            ledger = stripe.balanceTransactions(from, to);
        } catch (StripeClient.StripeException e) {
            return new Reconciliation(month.toString(), from, to, true, stripe.testMode(),
                    new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), List.of(),
                    "Stripe could not be read: " + e.getMessage());
        }

        List<Line> lines = new ArrayList<>();
        Set<String> seenIntents = new HashSet<>();
        long charges = 0, refunds = 0, fees = 0, net = 0, payouts = 0, other = 0;
        int matched = 0, unmatchedStripe = 0;

        for (BalanceLine b : ledger) {
            fees += b.feeCents();
            String kind = switch (b.type()) {
                case "charge", "payment" -> "charge";
                case "refund", "payment_refund" -> "refund";
                case "payout" -> "payout";
                default -> "other";
            };
            Recorded r = b.paymentIntentId() == null ? null : byIntent.get(b.paymentIntentId());
            switch (kind) {
                case "charge" -> {
                    charges += b.amountCents();
                    net += b.netCents();
                    if (b.paymentIntentId() != null) {
                        seenIntents.add(b.paymentIntentId());
                    }
                    if (r == null) {
                        unmatchedStripe++;
                        lines.add(new Line(b.created(), "Charge", b.id(), b.paymentIntentId(),
                                b.amountCents(), b.feeCents(), b.netCents(), null, null, null,
                                null, "stripe_only",
                                "In Stripe, with no payment recorded here. Taken outside this "
                                        + "system, or not yet synced."));
                    } else if (r.voided()) {
                        unmatchedStripe++;
                        lines.add(new Line(b.created(), "Charge", b.id(), b.paymentIntentId(),
                                b.amountCents(), b.feeCents(), b.netCents(), r.client(),
                                r.invoice(), r.paymentId(), 0L, "voided_here",
                                "Charged in Stripe, but the payment was voided here."));
                    } else if (r.cents() != b.amountCents()) {
                        unmatchedStripe++;
                        lines.add(new Line(b.created(), "Charge", b.id(), b.paymentIntentId(),
                                b.amountCents(), b.feeCents(), b.netCents(), r.client(),
                                r.invoice(), r.paymentId(), r.cents(), "amount_differs",
                                "The amount recorded here differs from the charge."));
                    } else {
                        matched++;
                        lines.add(new Line(b.created(), "Charge", b.id(), b.paymentIntentId(),
                                b.amountCents(), b.feeCents(), b.netCents(), r.client(),
                                r.invoice(), r.paymentId(), r.cents(), "matched", null));
                    }
                }
                case "refund" -> {
                    refunds += b.amountCents();
                    net += b.netCents();
                    lines.add(new Line(b.created(), "Refund", b.id(), b.paymentIntentId(),
                            b.amountCents(), b.feeCents(), b.netCents(),
                            r == null ? null : r.client(), r == null ? null : r.invoice(),
                            r == null ? null : r.paymentId(), null, "refund",
                            "Refunded in Stripe. Void or adjust the payment here to match."));
                }
                case "payout" -> {
                    payouts += b.amountCents();
                    lines.add(new Line(b.created(), "Payout to bank", b.id(), null,
                            b.amountCents(), b.feeCents(), b.netCents(), null, null, null, null,
                            "payout", null));
                }
                default -> {
                    other += b.netCents();
                    net += b.netCents();
                    lines.add(new Line(b.created(), label(b.type()), b.id(), b.paymentIntentId(),
                            b.amountCents(), b.feeCents(), b.netCents(), null, null, null, null,
                            "other", b.description()));
                }
            }
        }

        // Recorded here this month, with nothing in Stripe's month to match.
        int unmatchedRecorded = 0;
        long recorded = 0;
        for (Recorded r : inMonth) {
            if (r.voided()) {
                continue;
            }
            recorded += r.cents();
            if (r.intent() == null || !seenIntents.contains(r.intent())) {
                unmatchedRecorded++;
                lines.add(new Line(r.paidAt(), "Recorded here", null, r.intent(), 0, 0, 0,
                        r.client(), r.invoice(), r.paymentId(), r.cents(), "recorded_only",
                        "Recorded here this month, but not in Stripe's ledger for the month. "
                                + "Usually a charge made just before or after midnight UTC at "
                                + "the month's edge."));
            }
        }
        lines.sort((a, b) -> a.at().compareTo(b.at()));

        return new Reconciliation(month.toString(), from, to, true, stripe.testMode(),
                new Totals(charges, refunds, fees, net, payouts, other, recorded,
                        charges - recorded, matched, unmatchedStripe, unmatchedRecorded),
                lines, null);
    }

    private static String label(String type) {
        if (type == null || type.isBlank()) {
            return "Other";
        }
        String s = type.replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
