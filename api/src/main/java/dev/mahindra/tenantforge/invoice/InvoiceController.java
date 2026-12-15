package dev.mahindra.tenantforge.invoice;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/invoices")
class InvoiceController {

    private final InvoiceRepository invoices;

    InvoiceController(InvoiceRepository invoices) {
        this.invoices = invoices;
    }

    @GetMapping
    @Transactional(readOnly = true)
    List<InvoiceView> list() {
        // no "where tenant_id = ?" here on purpose: Row-Level Security adds it inside Postgres
        List<InvoiceView> views = new ArrayList<>();
        for (Invoice invoice : invoices.findTop100ByOrderByCreatedAtDesc()) {
            views.add(InvoiceView.of(invoice));
        }
        return views;
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    InvoiceView get(@PathVariable UUID id) {
        // Another tenant's id simply doesn't exist from here: RLS hides the row, so this is a 404, not a 403.
        Optional<Invoice> invoice = invoices.findById(id);
        if (invoice.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Invoice not found");
        }
        return InvoiceView.of(invoice.get());
    }

    @PostMapping
    @Transactional
    ResponseEntity<InvoiceView> create(@Valid @RequestBody NewInvoice body) {
        String currency = body.currency();
        if (currency == null) {
            currency = "INR";
        }
        Invoice invoice = new Invoice(body.number(), body.customer(), body.amountCents(), currency, body.dueOn());
        try {
            // saveAndFlush runs the INSERT now (not at commit), so a duplicate number is caught right here
            Invoice saved = invoices.saveAndFlush(invoice);
            return ResponseEntity.created(URI.create("/api/invoices/" + saved.getId())).body(InvoiceView.of(saved));
        } catch (DataIntegrityViolationException e) {
            // unique (tenant_id, number): the same number twice in one tenant (even two requests at once) -> 409.
            // Two different tenants may both use "INV-001".
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Invoice number already used");
        }
    }

    record NewInvoice(
            @NotBlank @Size(max = 40) String number,
            @NotBlank @Size(max = 120) String customer,
            @Min(0) long amountCents,
            @Pattern(regexp = "[A-Z]{3}") String currency,
            LocalDate dueOn) {
    }

    record InvoiceView(UUID id, String number, String customer, long amountCents, String currency, String status,
            LocalDate issuedOn, LocalDate dueOn, Instant createdAt) {
        static InvoiceView of(Invoice invoice) {
            return new InvoiceView(invoice.getId(), invoice.getNumber(), invoice.getCustomer(), invoice.getAmountCents(),
                    invoice.getCurrency(), invoice.getStatus(), invoice.getIssuedOn(), invoice.getDueOn(),
                    invoice.getCreatedAt());
        }
    }
}
