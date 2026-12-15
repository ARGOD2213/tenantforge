package dev.mahindra.tenantforge.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import dev.mahindra.tenantforge.IntegrationTest;
import dev.mahindra.tenantforge.aws.TenantFileStorage;
import dev.mahindra.tenantforge.invoice.Invoice;
import dev.mahindra.tenantforge.invoice.InvoiceRepository;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/**
 * A standard SQS queue can hand the same message to two workers at once. Only one of them may build and upload the
 * file; the other waits for it and then sees the job is already done.
 */
class ExportConcurrencyIT extends IntegrationTest {

    @MockitoBean
    TenantFileStorage storage;

    @Autowired
    ExportRepository exports;

    @Autowired
    InvoiceRepository invoices;

    @Autowired
    ExportProcessor processor;

    @Test
    void twoCopiesOfOneMessageProcessedAtTheSameTimeUploadTheFileOnce() throws Exception {
        asTenant(ZENITH, () -> invoices.save(new Invoice("ZEN-1", "Harbor Analytics", 42_000, "USD")));
        ExportJob job = asTenant(ZENITH, () -> exports.save(new ExportJob("invoices_csv", "admin@zenith")));
        // a slow upload keeps the first copy inside its transaction while the second copy starts
        doAnswer(invocation -> {
            Thread.sleep(700);
            return null;
        }).when(storage).put(anyString(), any(), anyString());

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> copies = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                copies.add(pool.submit(() -> {
                    start.await();
                    TenantContext.runAs(ZENITH, () -> processor.run(job.getId()));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> copy : copies) {
                copy.get();
            }
        } finally {
            pool.shutdownNow();
        }

        verify(storage, times(1)).put(anyString(), any(), anyString());
        ExportJob after = asTenant(ZENITH, () -> exports.findById(job.getId()).orElseThrow());
        assertThat(after.getStatus()).isEqualTo("done");
        assertThat(after.getRowsWritten()).isEqualTo(1);
    }
}
