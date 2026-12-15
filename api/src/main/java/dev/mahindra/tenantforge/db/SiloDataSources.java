package dev.mahindra.tenantforge.db;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.flywaydb.core.api.FlywayException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.dao.DataAccessResourceFailureException;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import dev.mahindra.tenantforge.TenantForgeProperties;
import dev.mahindra.tenantforge.tenancy.Tenant;

/**
 * One small connection pool per silo tenant, created the first time that tenant is served.
 * The tenant schema is migrated before the pool is handed out, so a newly onboarded silo just works.
 */
public class SiloDataSources implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SiloDataSources.class);

    private final TenantForgeProperties.Db db;
    private final TenantMigrations migrations;
    private final Map<UUID, HikariDataSource> pools = new ConcurrentHashMap<>();

    public SiloDataSources(TenantForgeProperties props, TenantMigrations migrations) {
        this.db = props.db();
        this.migrations = migrations;
    }

    public DataSource forTenant(Tenant tenant) {
        // computeIfAbsent on a ConcurrentHashMap: if two requests for a new silo arrive together, only one pool is
        // created (and the schema migrated once); the other request waits and gets the same pool.
        return pools.computeIfAbsent(tenant.id(), id -> create(tenant));
    }

    private HikariDataSource create(Tenant tenant) {
        String url = migrations.siloUrl(tenant.dbHost(), tenant.dbPort(), tenant.dbName());
        try {
            migrations.migrateTenantSchema(url);
        } catch (FlywayException e) {
            if (isConnectionFailure(e)) {
                // the silo is down: report it like any unreachable database (503 for this tenant), and since
                // computeIfAbsent caches nothing when this throws, the next request simply tries again
                throw new DataAccessResourceFailureException("Silo database of tenant " + tenant.slug() + " is unreachable", e);
            }
            throw e;
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("silo-" + tenant.slug());
        config.setJdbcUrl(url);
        config.setUsername(db.appUsername());
        config.setPassword(db.appPassword());
        config.setMaximumPoolSize(db.siloPoolSize());
        config.setMinimumIdle(0);
        log.info("Opened a dedicated pool for silo tenant {}", tenant.slug());
        return new HikariDataSource(config);
    }

    /** SQLState class 08 = connection exception (refused, dropped, unknown host...). */
    private static boolean isConnectionFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void destroy() {
        for (HikariDataSource pool : pools.values()) {
            pool.close();
        }
    }
}
