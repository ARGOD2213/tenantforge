package dev.mahindra.tenantforge.web;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import dev.mahindra.tenantforge.security.TenantClaims;
import dev.mahindra.tenantforge.tenancy.Plan;
import dev.mahindra.tenantforge.tenancy.Tenant;
import dev.mahindra.tenantforge.tenancy.TenantCatalog;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/** Who am I, which tenant, which plan, and what that plan allows. Used by the dashboard header. */
@RestController
class MeController {

    private final TenantCatalog catalog;

    MeController(TenantCatalog catalog) {
        this.catalog = catalog;
    }

    @GetMapping("/api/me")
    Me me(@AuthenticationPrincipal Jwt jwt) {
        Tenant tenant = catalog.find(TenantContext.require()).orElseThrow();
        Plan plan = catalog.plan(tenant.plan());
        String user = jwt.getClaimAsString("preferred_username");
        if (user == null) {
            user = jwt.getSubject();
        }
        // only our own roles; Keycloak also adds its default roles (offline_access, ...)
        List<String> tenantRoles = new ArrayList<>();
        for (String role : TenantClaims.roles(jwt)) {
            if (role.startsWith("tenant_")) {
                tenantRoles.add(role);
            }
        }
        return new Me(
                user,
                tenantRoles,
                new TenantView(tenant.id(), tenant.slug(), tenant.name(), tenant.plan(), tenant.tier().name()),
                new Limits(plan.ratePerSecond(), plan.burst()),
                new Entitlements(plan.exportsEnabled()));
    }

    record Me(String user, List<String> roles, TenantView tenant, Limits limits, Entitlements entitlements) {
    }

    record TenantView(UUID id, String slug, String name, String plan, String tier) {
    }

    record Limits(int requestsPerSecond, int burst) {
    }

    record Entitlements(boolean exports) {
    }
}
