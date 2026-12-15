package dev.mahindra.tenantforge.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;

import dev.mahindra.tenantforge.IntegrationTest;
import dev.mahindra.tenantforge.export.ExportJob;
import dev.mahindra.tenantforge.export.ExportProcessor;
import dev.mahindra.tenantforge.export.ExportRepository;
import dev.mahindra.tenantforge.invoice.Invoice;
import dev.mahindra.tenantforge.invoice.InvoiceRepository;

/**
 * Attempts to cross the tenant boundary from every direction the API offers: writes as well as reads, the export
 * worker, the HTTP surface, concurrent load on the shared pool, and the schema itself (so a new table cannot be added
 * without Row-Level Security).
 */
class CrossTenantAccessIT extends IntegrationTest {

    @Autowired
    InvoiceRepository invoices;

    @Autowired
    ExportRepository exports;

    @Autowired
    ExportProcessor exportProcessor;

    @Autowired
    MockMvc mvc;

    @Test
    void everyTenantTableForcesRowLevelSecurityInPooledAndSiloDatabases() {
        // touch orbit so its silo database is migrated
        asTenant(ORBIT, () -> invoices.count());
        for (String url : List.of(POSTGRES.getJdbcUrl(), POSTGRES.getJdbcUrl().replace("/tenantforge", "/silo_orbit"))) {
            JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(url, "test", "test"));
            List<Map<String, Object>> tables = admin.queryForList("""
                    select c.relname, c.relrowsecurity, c.relforcerowsecurity,
                           (select count(*) from pg_policies p
                             where p.schemaname = 'app' and p.tablename = c.relname
                               and p.qual like '%app.tenant_id%' and p.with_check like '%app.tenant_id%') as policies
                      from pg_class c join pg_namespace n on n.oid = c.relnamespace
                     where n.nspname = 'app' and c.relkind = 'r' and c.relname <> 'flyway_history'
                    """);
            assertThat(tables).as("tenant tables at %s", url).isNotEmpty();
            for (Map<String, Object> t : tables) {
                assertThat(t.get("relrowsecurity")).as("RLS enabled on %s at %s", t.get("relname"), url).isEqualTo(true);
                assertThat(t.get("relforcerowsecurity")).as("RLS forced on %s at %s", t.get("relname"), url).isEqualTo(true);
                assertThat(((Number) t.get("policies")).longValue())
                        .as("tenant policy with USING and WITH CHECK on %s at %s", t.get("relname"), url).isPositive();
            }
            assertThat(admin.queryForObject(
                    "select rolsuper or rolbypassrls from pg_roles where rolname = 'tf_app'", Boolean.class))
                    .as("runtime role can bypass RLS").isFalse();
        }
    }

    @Test
    void updatesAndDeletesWithNoWhereClauseNeverReachAnotherTenant() {
        asTenant(ZENITH, () -> invoices.save(new Invoice("Z-1", "Zenith customer", 5_000, "INR")));

        assertThat(asTenant(ACME, () -> jdbc.update("update app.invoices set amount_cents = 0, status = 'void'"))).isZero();
        assertThat(asTenant(ACME, () -> jdbc.update("delete from app.invoices"))).isZero();

        Invoice untouched = asTenant(ZENITH, () -> invoices.findAll().get(0));
        assertThat(untouched.getAmountCents()).isEqualTo(5_000);
        assertThat(untouched.getStatus()).isEqualTo("draft");
    }

    @Test
    void aRowCannotBeHandedOverToAnotherTenant() {
        asTenant(ACME, () -> invoices.save(new Invoice("A-1", "Acme customer", 100, "INR")));

        assertThatThrownBy(() -> asTenant(ACME, () -> jdbc.update(
                "update app.invoices set tenant_id = ?::uuid where number = 'A-1'", ZENITH.toString())))
                .hasStackTraceContaining("row-level security");
        assertThat(asTenant(ZENITH, () -> invoices.count())).isZero();
        assertThat(asTenant(ACME, () -> invoices.count())).isEqualTo(1);
    }

    @Test
    void pooledAndSiloTenantsNeverSeeEachOther() {
        asTenant(ACME, () -> invoices.save(new Invoice("A-1", "Acme customer", 100, "INR")));
        asTenant(ORBIT, () -> invoices.save(new Invoice("O-1", "Orbit customer", 100, "INR")));

        assertThat(asTenant(ACME, () -> invoices.findAll())).extracting(Invoice::getNumber).containsExactly("A-1");
        assertThat(asTenant(ORBIT, () -> invoices.findAll())).extracting(Invoice::getNumber).containsExactly("O-1");
    }

    @Test
    void exportJobsAreIsolatedLikeInvoices() {
        ExportJob zenithJob = asTenant(ZENITH, () -> exports.save(new ExportJob("invoices_csv", "admin@zenith")));

        assertThat(asTenant(ACME, () -> exports.findById(zenithJob.getId()))).isEmpty();
        assertThat(asTenant(ACME, () -> exports.findTop20ByOrderByCreatedAtDesc())).isEmpty();
        assertThat(asTenant(ZENITH, () -> exports.findById(zenithJob.getId()))).isPresent();
    }

    @Test
    void aQueueMessageNamingAnotherTenantsJobCannotRunIt() {
        ExportJob zenithJob = asTenant(ZENITH, () -> exports.save(new ExportJob("invoices_csv", "admin@zenith")));

        // a forged or misrouted message: acme bound on the worker, zenith's export id in the payload
        assertThatThrownBy(() -> TenantContext.runAs(ACME, () -> exportProcessor.run(zenithJob.getId())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not visible to this tenant");

        assertThat(asTenant(ZENITH, () -> exports.findById(zenithJob.getId())).orElseThrow().getStatus())
                .isEqualTo("queued");
    }

    @Test
    void tenantNamedInTheBodyOrAHeaderIsIgnoredOnlyTheTokenCounts() throws Exception {
        mvc.perform(post("/api/invoices").with(user(ACME, "tenant_member"))
                        .header("X-Tenant-Id", ZENITH.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"number\":\"SPOOF-1\",\"customer\":\"x\",\"amountCents\":1,\"tenantId\":\"" + ZENITH + "\"}"))
                .andExpect(status().isCreated());

        assertThat(asTenant(ZENITH, () -> invoices.count())).isZero();
        assertThat(asTenant(ACME, () -> invoices.findAll()))
                .singleElement()
                .satisfies(i -> assertThat(i.getTenantId()).isEqualTo(ACME));
    }

    @Test
    void anotherTenantsExportIsA404OverHttp() throws Exception {
        ExportJob zenithJob = asTenant(ZENITH, () -> exports.save(new ExportJob("invoices_csv", "admin@zenith")));

        mvc.perform(get("/api/exports/" + zenithJob.getId()).with(user(ACME, "tenant_admin")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/exports").with(user(ACME, "tenant_admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/exports/" + zenithJob.getId()).with(user(ZENITH, "tenant_admin")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("queued"));
    }

    @Test
    void theRequestThreadIsUnboundAfterEveryRequestEvenAFailedOne() throws Exception {
        mvc.perform(get("/api/invoices").with(user(ACME, "tenant_member"))).andExpect(status().isOk());
        assertThat(TenantContext.current()).isEmpty();

        mvc.perform(get("/api/invoices/" + UUID.randomUUID()).with(user(ZENITH, "tenant_member")))
                .andExpect(status().isNotFound());
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void concurrentWorkForDifferentTenantsOnTheSharedPoolNeverMixesRows() throws Exception {
        asTenant(ACME, () -> invoices.saveAll(List.of(
                new Invoice("A-1", "a", 1, "INR"), new Invoice("A-2", "a", 1, "INR"), new Invoice("A-3", "a", 1, "INR"))));
        asTenant(ZENITH, () -> invoices.saveAll(List.of(
                new Invoice("Z-1", "z", 1, "INR"), new Invoice("Z-2", "z", 1, "INR"))));
        asTenant(ORBIT, () -> invoices.save(new Invoice("O-1", "o", 1, "INR")));

        Map<UUID, String> prefix = Map.of(ACME, "A-", ZENITH, "Z-", ORBIT, "O-");
        Map<UUID, Integer> expected = Map.of(ACME, 3, ZENITH, 2, ORBIT, 1);
        List<UUID> tenants = List.of(ACME, ZENITH, ORBIT);
        ConcurrentLinkedQueue<String> leaks = new ConcurrentLinkedQueue<>();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 300; i++) {
                futures.add(pool.submit(() -> {
                    UUID tenant = tenants.get(ThreadLocalRandom.current().nextInt(tenants.size()));
                    List<String> seen = asTenant(tenant, () -> jdbc.queryForList("select number from app.invoices", String.class));
                    if (seen.size() != expected.get(tenant) || !seen.stream().allMatch(n -> n.startsWith(prefix.get(tenant)))) {
                        leaks.add(tenant + " saw " + seen);
                    }
                    if (TenantContext.current().isPresent()) {
                        leaks.add("tenant still bound on worker thread after " + tenant);
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(leaks).isEmpty();
    }
}
