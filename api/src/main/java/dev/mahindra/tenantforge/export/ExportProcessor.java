package dev.mahindra.tenantforge.export;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import dev.mahindra.tenantforge.aws.TenantFileStorage;
import dev.mahindra.tenantforge.invoice.Invoice;
import dev.mahindra.tenantforge.invoice.InvoiceRepository;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/**
 * Builds a tenant's invoice CSV and stores it under the tenant's S3 prefix. Runs on a worker with the tenant bound
 * from the queue message, so the same RLS rules apply as in the API: the query has no tenant filter and still only
 * ever sees this tenant's rows.
 */
@Component
public class ExportProcessor {

    private final ExportRepository exports;
    private final InvoiceRepository invoices;
    private final TenantFileStorage storage;

    public ExportProcessor(ExportRepository exports, InvoiceRepository invoices, TenantFileStorage storage) {
        this.exports = exports;
        this.invoices = invoices;
        this.storage = storage;
    }

    @Transactional
    public void run(UUID exportId) {
        // Row lock for the whole export: SQS can deliver the same message twice, even to two workers at once. The
        // second copy blocks here until the first commits, then sees "done" and does nothing.
        ExportJob job = exports.lockById(exportId)
                .orElseThrow(() -> new IllegalStateException("Export " + exportId + " is not visible to this tenant"));
        if ("done".equals(job.getStatus())) {
            return; // SQS is at-least-once: a redelivered message is a no-op
        }
        job.running();
        StringBuilder csv = new StringBuilder("number,customer,amount,currency,status,issued_on,due_on\n");
        int rows = 0;
        // Streams rows from the database instead of loading them all; RLS limits the query to this tenant.
        try (Stream<Invoice> stream = invoices.streamAllByOrderByIssuedOnAscNumberAsc()) {
            Iterator<Invoice> iterator = stream.iterator();
            while (iterator.hasNext()) {
                csv.append(csvLine(iterator.next()));
                rows++;
            }
        }
        // same key for the same export id: a redelivered message that gets this far overwrites the same file
        String key = TenantFileStorage.exportKey(TenantContext.require(), exportId);
        storage.put(key, csv.toString().getBytes(StandardCharsets.UTF_8), "text/csv");
        job.done(key, rows);
    }

    private static String csvLine(Invoice invoice) {
        String amount = String.format("%d.%02d", invoice.getAmountCents() / 100, invoice.getAmountCents() % 100);
        String dueOn = "";
        if (invoice.getDueOn() != null) {
            dueOn = invoice.getDueOn().toString();
        }
        return cell(invoice.getNumber()) + ','
                + cell(invoice.getCustomer()) + ','
                + amount + ','
                + invoice.getCurrency() + ','
                + invoice.getStatus() + ','
                + invoice.getIssuedOn() + ','
                + dueOn + '\n';
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(UUID exportId, String reason) {
        // REQUIRES_NEW: runs in its own transaction, so "failed" is saved even though run() rolled back
        String shortReason = reason;
        if (shortReason.length() > 500) {
            shortReason = shortReason.substring(0, 500);
        }
        Optional<ExportJob> job = exports.findById(exportId);
        if (job.isPresent()) {
            job.get().failed(shortReason);
        }
    }

    /** One CSV cell: quoted when needed, and never something a spreadsheet would run as a formula. */
    static String cell(String value) {
        // Invoice numbers and customer names are typed by users. A cell starting with = + - @ (or a tab / carriage
        // return) is treated as a formula by Excel and Sheets, so prefix it with ' to keep it plain text.
        String text = value;
        if (!text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        if (text.contains(",") || text.contains("\"") || text.contains("\n") || text.contains("\r")) {
            return "\"" + text.replace("\"", "\"\"") + "\"";
        }
        return text;
    }
}
