package dev.mahindra.tenantforge.db;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import dev.mahindra.tenantforge.TenantForgeProperties;
import dev.mahindra.tenantforge.tenancy.Tenant;

/** A silo database that can't be reached on first use is a temporary outage (503), not a server bug (500). */
class SiloDataSourcesTest {

    @Test
    void anUnreachableSiloOnFirstUseIsReportedAsAResourceFailureAndCanBeRetried() {
        // port 1: nothing listens there, so the connection is refused straight away
        TenantForgeProperties.Db db = new TenantForgeProperties.Db(
                "jdbc:postgresql://127.0.0.1:1/tenantforge", "tf_app", "app", "tf_owner", "owner", 10, 4);
        TenantForgeProperties props = new TenantForgeProperties(db, null, null, null, null, null, false);
        SiloDataSources silos = new SiloDataSources(props, new TenantMigrations(props));
        Tenant orbit = new Tenant(UUID.randomUUID(), "orbit", "Orbit", "enterprise", Tenant.Tier.SILO,
                null, null, "silo_orbit", null, "active");

        assertThatThrownBy(() -> silos.forTenant(orbit))
                .isInstanceOf(DataAccessResourceFailureException.class)
                .hasMessageContaining("orbit");
        // nothing half-built was cached: the next request tries again
        assertThatThrownBy(() -> silos.forTenant(orbit)).isInstanceOf(DataAccessResourceFailureException.class);
        silos.destroy();
    }
}
