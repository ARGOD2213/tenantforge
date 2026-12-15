-- Stripe does not deliver events in order. billing_event_at keeps the "created" time of the last Stripe event applied
-- to the tenant, so an older event that arrives late is recognised and skipped instead of undoing a newer change.
-- Nullable with no default: a catalog-only change, no table rewrite.

alter table catalog.tenants add column billing_event_at timestamptz;
