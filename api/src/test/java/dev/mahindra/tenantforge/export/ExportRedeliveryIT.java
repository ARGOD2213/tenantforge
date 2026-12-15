package dev.mahindra.tenantforge.export;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import dev.mahindra.tenantforge.IntegrationTest;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/** SQS delivers at least once: a second delivery of a finished export must not run it again. */
class ExportRedeliveryIT extends IntegrationTest {

    @Autowired
    ExportRepository exports;

    @Autowired
    ExportProcessor processor;

    @Test
    void aRedeliveredMessageForAFinishedExportIsANoOp() {
        ExportJob job = asTenant(ACME, () -> exports.save(new ExportJob("invoices_csv", "admin@acme")));
        asTenant(ACME, () -> jdbc.update(
                "update app.exports set status = 'done', s3_key = 'tenants/x/exports/original.csv', rows_written = 7 where id = ?",
                job.getId()));

        // would rewrite the file and the row count if it ran again; S3 is not even reached
        TenantContext.runAs(ACME, () -> processor.run(job.getId()));

        ExportJob after = asTenant(ACME, () -> exports.findById(job.getId()).orElseThrow());
        assertThat(after.getStatus()).isEqualTo("done");
        assertThat(after.getRowsWritten()).isEqualTo(7);
        assertThat(after.getS3Key()).isEqualTo("tenants/x/exports/original.csv");
    }
}
