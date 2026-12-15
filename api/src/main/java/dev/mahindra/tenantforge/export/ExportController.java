package dev.mahindra.tenantforge.export;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import dev.mahindra.tenantforge.aws.TenantFileStorage;
import dev.mahindra.tenantforge.tenancy.Plan;
import dev.mahindra.tenantforge.tenancy.Tenant;
import dev.mahindra.tenantforge.tenancy.TenantCatalog;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/**
 * Exports are slow, so the request only records the job and queues it ({@code 202 Accepted}); a worker does the work.
 * Admins only, and only on plans that include exports.
 */
@RestController
@RequestMapping("/api/exports")
class ExportController {

    private final ExportRepository exports;
    private final ExportQueue queue;
    private final TenantCatalog catalog;
    private final TenantFileStorage storage;
    private final ExportProcessor processor;

    ExportController(ExportRepository exports, ExportQueue queue, TenantCatalog catalog, TenantFileStorage storage,
            ExportProcessor processor) {
        this.exports = exports;
        this.queue = queue;
        this.catalog = catalog;
        this.storage = storage;
        this.processor = processor;
    }

    @PostMapping
    @PreAuthorize("hasRole('tenant_admin')")
    @Transactional
    ResponseEntity<ExportView> request(@AuthenticationPrincipal Jwt jwt) {
        Tenant tenant = catalog.find(TenantContext.require()).orElseThrow();
        Plan plan = catalog.plan(tenant.plan());
        if (!plan.exportsEnabled()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Exports are not included in the '" + plan.code() + "' plan");
        }
        ExportJob job = exports.save(new ExportJob("invoices_csv", jwt.getSubject()));
        // The SQS message is sent only AFTER this transaction commits, so the worker never receives an id whose row
        // doesn't exist yet. The message carries the tenant id so the worker can bind the same tenant.
        ExportQueue.ExportMessage message = new ExportQueue.ExportMessage(job.getId(), tenant.id(), job.getKind());
        queue.sendAfterCommit(message, () -> {
            // SQS is down: the row is committed but no worker will ever see it. Mark it failed so it doesn't sit in
            // "queued" forever, and tell the caller to ask again.
            processor.markFailed(job.getId(), "Could not queue the export; request it again");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The export queue is unavailable, try again shortly");
        });
        return ResponseEntity.accepted().location(URI.create("/api/exports/" + job.getId())).body(view(job));
    }

    @GetMapping
    @Transactional(readOnly = true)
    List<ExportView> recent() {
        List<ExportView> views = new ArrayList<>();
        for (ExportJob job : exports.findTop20ByOrderByCreatedAtDesc()) {
            views.add(view(job));
        }
        return views;
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    ExportView get(@PathVariable UUID id) {
        // another tenant's export id is hidden by RLS, so it is a 404 like any unknown id
        Optional<ExportJob> job = exports.findById(id);
        if (job.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Export not found");
        }
        return view(job.get());
    }

    private ExportView view(ExportJob job) {
        String url = null;
        if ("done".equals(job.getStatus())) {
            url = storage.downloadUrl(job.getS3Key()).toString(); // short-lived presigned S3 link
        }
        return new ExportView(job.getId(), job.getKind(), job.getStatus(), job.getRowsWritten(), job.getError(),
                job.getCreatedAt(), job.getCompletedAt(), url);
    }

    record ExportView(UUID id, String kind, String status, Integer rows, String error, Instant createdAt,
            Instant completedAt, String downloadUrl) {
    }
}
