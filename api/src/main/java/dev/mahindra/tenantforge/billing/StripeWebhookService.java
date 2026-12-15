package dev.mahindra.tenantforge.billing;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.JsonNode;

import dev.mahindra.tenantforge.TenantForgeProperties;
import dev.mahindra.tenantforge.tenancy.Tenant;
import dev.mahindra.tenantforge.tenancy.TenantCatalog;

/**
 * Stripe is the billing source of truth; this keeps each tenant's plan (and so its limits and entitlements) in step.
 *
 * <p>Idempotent: the event id is recorded in {@code catalog.processed_stripe_events} in the same transaction as the
 * plan change. A redelivered event finds its id already there and is acknowledged without being applied twice.
 */
@Service
public class StripeWebhookService {

    private static final Logger log = LoggerFactory.getLogger(StripeWebhookService.class);
    private static final Set<String> PAID_STATUSES = Set.of("active", "trialing", "past_due");

    private final JdbcTemplate catalogJdbc;
    private final TransactionTemplate catalogTx;
    private final TenantCatalog catalog;
    private final TenantForgeProperties.Stripe stripe;

    public StripeWebhookService(@Qualifier("catalogJdbc") JdbcTemplate catalogJdbc,
            @Qualifier("catalogTx") TransactionTemplate catalogTx, TenantCatalog catalog, TenantForgeProperties props) {
        this.catalogJdbc = catalogJdbc;
        this.catalogTx = catalogTx;
        this.catalog = catalog;
        this.stripe = props.stripe();
    }

    public Outcome handle(JsonNode event) {
        String eventId = event.path("id").asText();
        String type = event.path("type").asText();
        OffsetDateTime createdAt = createdAt(event);
        // The event id insert and the plan change commit together: if applying fails, the id rolls back too and
        // Stripe's retry is processed normally. ON CONFLICT DO NOTHING makes a duplicate delivery insert 0 rows.
        Outcome outcome = catalogTx.execute(tx -> {
            int fresh = catalogJdbc.update(
                    "insert into catalog.processed_stripe_events (event_id, type) values (?, ?) on conflict (event_id) do nothing",
                    eventId, type);
            if (fresh == 0) {
                return Outcome.duplicate();
            }
            return switch (type) {
                case "customer.subscription.created", "customer.subscription.updated" ->
                        applySubscription(event.path("data").path("object"), false, createdAt);
                case "customer.subscription.deleted" -> applySubscription(event.path("data").path("object"), true, createdAt);
                default -> Outcome.ignored();
            };
        });
        if (outcome.tenantId() != null) {
            catalog.evict(outcome.tenantId()); // after commit: next request reads the new plan
        }
        log.info("Stripe event {} ({}) → {}", eventId, type, outcome.status());
        return outcome;
    }

    private Outcome applySubscription(JsonNode subscription, boolean deleted, OffsetDateTime createdAt) {
        String customer = text(subscription.path("customer"));
        Optional<UUID> tenantId = findTenant(subscription, customer);
        if (tenantId.isEmpty()) {
            return Outcome.ignored();
        }
        String plan;
        if (deleted || !PAID_STATUSES.contains(subscription.path("status").asText())) {
            plan = "free";
        } else {
            String lookupKey = text(subscription.path("items").path("data").path(0).path("price").path("lookup_key"));
            plan = null;
            if (lookupKey != null) {
                plan = stripe.pricePlans().get(lookupKey);
            }
            if (plan == null) {
                log.warn("Stripe price lookup_key {} is not mapped to a plan; leaving tenant unchanged", lookupKey);
                return Outcome.ignored();
            }
        }
        int updated = catalog.updatePlan(tenantId.get(), plan, customer, createdAt);
        if (updated == 0) {
            // a newer event for this tenant was applied already (Stripe doesn't guarantee order): keep that one
            log.info("Stripe event for tenant {} is older than the last one applied; skipping", tenantId.get());
            return Outcome.stale();
        }
        return new Outcome("processed", tenantId.get(), plan);
    }

    /** Which tenant: the tenant_id we put in the subscription's metadata, else the tenant with this Stripe customer. */
    private Optional<UUID> findTenant(JsonNode subscription, String customer) {
        Optional<UUID> fromMetadata = parseUuid(text(subscription.path("metadata").path("tenant_id")));
        if (fromMetadata.isPresent()) {
            // The id must name a real tenant: an unknown id is "ignored", not reported as "stale" by the UPDATE below.
            Optional<Tenant> byId = catalog.find(fromMetadata.get());
            if (byId.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(byId.get().id());
        }
        if (customer == null) {
            return Optional.empty();
        }
        Optional<Tenant> byCustomer = catalog.findByStripeCustomer(customer);
        if (byCustomer.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(byCustomer.get().id());
    }

    /** The event's "created" time (unix seconds), or null when the event has none. */
    private static OffsetDateTime createdAt(JsonNode event) {
        JsonNode created = event.path("created");
        if (!created.canConvertToLong()) {
            return null;
        }
        return OffsetDateTime.ofInstant(Instant.ofEpochSecond(created.asLong()), ZoneOffset.UTC);
    }

    private static String text(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asText();
    }

    private static Optional<UUID> parseUuid(String value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public record Outcome(String status, UUID tenantId, String plan) {
        static Outcome duplicate() {
            return new Outcome("duplicate", null, null);
        }

        static Outcome stale() {
            return new Outcome("stale", null, null);
        }

        static Outcome ignored() {
            return new Outcome("ignored", null, null);
        }
    }
}
