package com.advisory.api.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest;

/**
 * A thin client for the Stripe REST API (https://docs.stripe.com/api).
 *
 * <p>The keys come from one Secrets Manager secret
 * ({@code STRIPE_SECRET_ARN}) holding
 * {@code {"secret_key":"sk_...","webhook_secret":"whsec_..."}}, or from
 * {@code STRIPE_SECRET_KEY} / {@code STRIPE_WEBHOOK_SECRET} locally. Without
 * a secret key, card payments are simply off: {@link #enabled()} is false
 * and nothing calls out. The secret is read lazily and retried, so a value
 * set after the service started is picked up without a redeploy.
 *
 * <p>No card details ever reach this service. The customer pays on a page
 * Stripe hosts; this only asks Stripe to create that page and later asks
 * what happened.
 */
@Component
public class StripeClient {

    private static final Logger log = LoggerFactory.getLogger(StripeClient.class);
    private static final Duration RETRY_AFTER = Duration.ofMinutes(5);
    /** How far a webhook's timestamp may be from now before it is refused. */
    private static final long WEBHOOK_TOLERANCE_SECONDS = 300;

    public static class StripeException extends RuntimeException {
        public final int status;

        StripeException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    public record Session(String id, String url, String status, String paymentStatus,
            String paymentIntentId, long amountTotal) {

        public boolean paid() {
            return "paid".equals(paymentStatus);
        }

        public boolean expired() {
            return "expired".equals(status);
        }
    }

    /** One line of Stripe's ledger: a charge, a refund, a payout or a fee. */
    public record BalanceLine(String id, String type, long amountCents, long feeCents,
            long netCents, Instant created, String sourceId, String paymentIntentId,
            String description) {}

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .proxy(ProxySelector.getDefault())
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final String base;
    private final String configuredKey;
    private final String configuredWebhookSecret;
    private volatile String secretKey;
    private volatile String webhookSecret;
    private volatile Instant lastAttempt = Instant.EPOCH;

    public StripeClient(@Value("${STRIPE_SECRET_KEY:}") String configuredKey,
            @Value("${STRIPE_WEBHOOK_SECRET:}") String configuredWebhookSecret,
            // Overridden only by tests that stand in for Stripe.
            @Value("${STRIPE_API_BASE:https://api.stripe.com/v1}") String base) {
        this.base = base.replaceAll("/+$", "");
        this.configuredKey = configuredKey;
        this.configuredWebhookSecret = configuredWebhookSecret;
    }

    /** True when a secret key is available. */
    public boolean enabled() {
        return key() != null;
    }

    /** True for a test-mode key: no real money moves. */
    public boolean testMode() {
        String k = key();
        return k != null && !k.startsWith("sk_live_") && !k.startsWith("rk_live_");
    }

    public boolean webhookConfigured() {
        key();
        return webhookSecret != null;
    }

    private String key() {
        if (secretKey != null) {
            return secretKey;
        }
        if (!configuredKey.isBlank()) {
            secretKey = configuredKey.trim();
            webhookSecret = configuredWebhookSecret.isBlank() ? null : configuredWebhookSecret.trim();
            return secretKey;
        }
        String arn = System.getenv("STRIPE_SECRET_ARN");
        if (arn == null || arn.isBlank() || Instant.now().isBefore(lastAttempt.plus(RETRY_AFTER))) {
            return null;
        }
        synchronized (this) {
            lastAttempt = Instant.now();
            try (SecretsManagerClient sm = SecretsManagerClient.create()) {
                String raw = sm.getSecretValue(GetSecretValueRequest.builder().secretId(arn)
                        .build()).secretString();
                JsonNode node = json.readTree(raw == null ? "{}" : raw.trim());
                String k = node.path("secret_key").asText("").trim();
                String w = node.path("webhook_secret").asText("").trim();
                if (k.isEmpty() || k.equals("REPLACE_ME")) {
                    log.warn("The Stripe secret has no secret_key; card payments are off");
                    return null;
                }
                webhookSecret = w.isEmpty() || w.equals("REPLACE_ME") ? null : w;
                secretKey = k;
                log.info("Stripe key loaded from Secrets Manager; card payments are on ({} mode, "
                        + "webhook {})", testMode() ? "test" : "live",
                        webhookSecret == null ? "not configured" : "configured");
                return secretKey;
            } catch (Exception e) {
                log.warn("Could not read the Stripe secret ({}); card payments are off",
                        e.getClass().getSimpleName());
                return null;
            }
        }
    }

    /* ------------------------------------------------------------ checkout */

    /**
     * Creates a hosted payment page for one amount.
     *
     * @param metadata copied onto both the session and the payment intent, so
     *     the charge can be traced back from Stripe's side too
     */
    public Session createCheckout(long amountCents, String itemName, String description,
            String customerEmail, String successUrl, String cancelUrl, String reference,
            Map<String, String> metadata) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("mode", "payment");
        form.put("success_url", successUrl);
        form.put("cancel_url", cancelUrl);
        form.put("client_reference_id", reference);
        form.put("line_items[0][quantity]", "1");
        form.put("line_items[0][price_data][currency]", "usd");
        form.put("line_items[0][price_data][unit_amount]", String.valueOf(amountCents));
        form.put("line_items[0][price_data][product_data][name]", itemName);
        form.put("payment_intent_data[description]", description);
        if (customerEmail != null && !customerEmail.isBlank()) {
            form.put("customer_email", customerEmail);
        }
        metadata.forEach((k, v) -> {
            form.put("metadata[" + k + "]", v);
            form.put("payment_intent_data[metadata][" + k + "]", v);
        });
        return session(call("POST", "/checkout/sessions", form));
    }

    public Session session(String id) {
        return session(call("GET", "/checkout/sessions/" + enc(id), null));
    }

    private static Session session(JsonNode n) {
        return new Session(n.path("id").asText(), n.path("url").asText(null),
                n.path("status").asText(""), n.path("payment_status").asText(""),
                n.path("payment_intent").isTextual() ? n.path("payment_intent").asText() : null,
                n.path("amount_total").asLong(0));
    }

    /* -------------------------------------------------------------- ledger */

    /**
     * Every balance transaction created in the window, oldest first. The
     * source is expanded so a charge carries its payment intent, which is
     * what our own records are keyed on.
     */
    public List<BalanceLine> balanceTransactions(Instant from, Instant to) {
        List<BalanceLine> out = new ArrayList<>();
        String after = null;
        // Bounded: 50 pages of 100 is far more than a month here will hold,
        // and a runaway loop against someone else's API is worse than a
        // truncated report.
        for (int page = 0; page < 50; page++) {
            StringBuilder q = new StringBuilder("/balance_transactions?limit=100")
                    // Brackets are not legal in a URI as written.
                    .append("&created%5Bgte%5D=").append(from.getEpochSecond())
                    .append("&created%5Blt%5D=").append(to.getEpochSecond())
                    .append("&expand%5B%5D=data.source");
            if (after != null) {
                q.append("&starting_after=").append(enc(after));
            }
            JsonNode r = call("GET", q.toString(), null);
            for (JsonNode n : r.path("data")) {
                JsonNode source = n.path("source");
                String sourceId = source.isObject() ? source.path("id").asText(null)
                        : source.isTextual() ? source.asText() : null;
                String intent = null;
                if (source.isObject()) {
                    JsonNode pi = source.path("payment_intent");
                    intent = pi.isTextual() ? pi.asText() : pi.path("id").asText(null);
                    // A refund points at its charge; the intent is one hop on.
                    if (intent == null && source.path("charge").isObject()) {
                        JsonNode cpi = source.path("charge").path("payment_intent");
                        intent = cpi.isTextual() ? cpi.asText() : null;
                    }
                }
                out.add(new BalanceLine(n.path("id").asText(), n.path("type").asText(""),
                        n.path("amount").asLong(0), n.path("fee").asLong(0),
                        n.path("net").asLong(0),
                        Instant.ofEpochSecond(n.path("created").asLong(0)), sourceId, intent,
                        n.path("description").asText(null)));
                after = n.path("id").asText();
            }
            if (!r.path("has_more").asBoolean(false)) {
                break;
            }
        }
        out.sort((a, b) -> a.created().compareTo(b.created()));
        return out;
    }

    /* ------------------------------------------------------------- webhook */

    /**
     * Checks a webhook's signature and returns its event, or null if the
     * signature is missing, wrong or stale. Stripe signs
     * {@code timestamp + "." + body} with the endpoint's secret.
     */
    public JsonNode verifiedEvent(String payload, String signatureHeader) {
        key();
        String secret = webhookSecret;
        if (secret == null || signatureHeader == null || payload == null) {
            return null;
        }
        String timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            if (kv[0].equals("t")) {
                timestamp = kv[1];
            } else if (kv[0].equals("v1")) {
                signatures.add(kv[1]);
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            return null;
        }
        try {
            long t = Long.parseLong(timestamp);
            if (Math.abs(Instant.now().getEpochSecond() - t) > WEBHOOK_TOLERANCE_SECONDS) {
                return null;
            }
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] expected = mac.doFinal((timestamp + "." + payload)
                    .getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(expected);
            for (String s : signatures) {
                // Constant time, so the comparison leaks nothing about the secret.
                if (MessageDigest.isEqual(hex.getBytes(StandardCharsets.UTF_8),
                        s.getBytes(StandardCharsets.UTF_8))) {
                    return json.readTree(payload);
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    /* ---------------------------------------------------------------- http */

    private JsonNode call(String method, String path, Map<String, String> form) {
        String k = key();
        if (k == null) {
            throw new StripeException(503, "Card payments are not set up");
        }
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + k);
            if ("POST".equals(method)) {
                StringBuilder body = new StringBuilder();
                if (form != null) {
                    form.forEach((name, value) -> {
                        if (body.length() > 0) {
                            body.append('&');
                        }
                        body.append(enc(name)).append('=').append(enc(value));
                    });
                }
                b.header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            } else {
                b.GET();
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode node = json.readTree(r.body() == null || r.body().isBlank() ? "{}" : r.body());
            if (r.statusCode() >= 300) {
                String message = node.path("error").path("message").asText("Stripe refused the request");
                // The message, never the key or the request.
                log.warn("Stripe {} {} failed with {}: {}", method, path.split("\\?")[0],
                        r.statusCode(), message);
                throw new StripeException(r.statusCode(), message);
            }
            return node;
        } catch (StripeException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StripeException(503, "Stripe could not be reached");
        } catch (Exception e) {
            log.warn("Stripe {} {} failed: {}", method, path.split("\\?")[0],
                    e.getClass().getSimpleName());
            throw new StripeException(503, "Stripe could not be reached");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
