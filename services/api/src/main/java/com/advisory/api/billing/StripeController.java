package com.advisory.api.billing;

import com.advisory.api.auth.CurrentUser;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.YearMonth;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Card payments: the client's Pay button, the link staff can send, the page
 * a payer lands on afterwards, Stripe's webhook and the reconciliation
 * report.
 */
@RestController
public class StripeController {

    private final StripeService stripe;
    private final StripeClient client;

    public StripeController(StripeService stripe, StripeClient client) {
        this.stripe = stripe;
        this.client = client;
    }

    /* -------------------------------------------------------------- client */

    public record PayRequest(Long invoiceId, String amount) {}

    /** A signed-in client pays an invoice, or an amount on account. */
    @PostMapping("/api/billing/pay")
    public StripeService.Checkout pay(@AuthenticationPrincipal Jwt jwt,
            @RequestBody PayRequest r) {
        CurrentUser user = CurrentUser.from(jwt);
        return stripe.start(user.requireClientId(), r.invoiceId(), cents(r.amount()),
                user.email(), user.id(), "portal");
    }

    /* --------------------------------------------------------------- admin */

    public record LinkRequest(Long clientId, Long invoiceId, String amount) {}

    /** Staff make a payment link to send to a client. */
    @PostMapping("/api/admin/billing/stripe/links")
    public StripeService.Checkout link(@AuthenticationPrincipal Jwt jwt,
            @RequestBody LinkRequest r) {
        if (r.clientId() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a client");
        }
        return stripe.start(r.clientId(), r.invoiceId(), cents(r.amount()), null,
                CurrentUser.from(jwt).id(), "admin");
    }

    @GetMapping("/api/admin/billing/stripe/status")
    public StripeService.Status status() {
        return stripe.status();
    }

    @GetMapping("/api/admin/reports/stripe")
    public StripeService.Reconciliation reconciliation(@RequestParam String month) {
        try {
            return stripe.reconcile(YearMonth.parse(month));
        } catch (java.time.format.DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Month must be YYYY-MM");
        }
    }

    public record Synced(int recorded) {}

    /** Checks every unpaid link with Stripe and records any that were paid. */
    @PostMapping("/api/admin/reports/stripe/sync")
    public Synced sync() {
        return new Synced(stripe.syncOpen());
    }

    /* -------------------------------------------------------------- public */

    public record Confirm(String sessionId) {}

    /**
     * Where a payer lands after Stripe. The session id is the credential:
     * long, random, and known only to Stripe and whoever just paid. The
     * answer says no more than the payer already knows.
     */
    @PostMapping("/api/public/stripe/confirm")
    public StripeService.Outcome confirm(@RequestBody Confirm r) {
        return stripe.settle(r.sessionId());
    }

    /**
     * Stripe's webhook. Unsigned or badly signed calls are refused; a signed
     * event is acted on once however often Stripe retries it.
     */
    @PostMapping("/api/public/stripe/webhook")
    public ResponseEntity<Void> webhook(@RequestBody String payload,
            @RequestHeader(name = "Stripe-Signature", required = false) String signature) {
        JsonNode event = client.verifiedEvent(payload, signature);
        if (event == null) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).build();
        }
        stripe.handle(event);
        return ResponseEntity.ok().build();
    }

    private static Long cents(String amount) {
        if (amount == null || amount.isBlank()) {
            return null;
        }
        try {
            return new BigDecimal(amount.trim().replace(",", "").replace("$", ""))
                    .movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact();
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enter the amount as a number");
        }
    }
}
