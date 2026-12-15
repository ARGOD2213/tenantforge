package dev.mahindra.tenantforge.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;

import dev.mahindra.tenantforge.tenancy.TenantCatalog;
import dev.mahindra.tenantforge.tenancy.TenantContext;

/** Postgres being unreachable is a temporary 503 with Retry-After, not a 500. */
class StoreUnavailableTest {

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
        TenantContext.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void tenantLookupFailingBecausePostgresIsDownAnswers503AndBindsNoTenant() throws Exception {
        TenantCatalog catalog = mock(TenantCatalog.class);
        when(catalog.find(any())).thenThrow(new CannotGetJdbcConnectionException("Connection refused"));
        TenantResolutionFilter filter = new TenantResolutionFilter(catalog, mock(ObjectProvider.class));

        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("alice")
                .claim("tenant_id", TENANT.toString()).issuedAt(Instant.now()).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(new MockHttpServletRequest("GET", "/api/invoices"), response, chain);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("2");
        assertThat(response.getContentAsString()).contains("store_unavailable");
        assertThat(chain.getRequest()).as("the request must not reach the controller").isNull();
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    void aTransactionThatCannotStartAnswers503() {
        ResponseEntity<Map<String, String>> answer = new ApiErrors()
                .storeUnavailable(new CannotCreateTransactionException("Could not open JPA EntityManager for transaction"));

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(answer.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        assertThat(answer.getBody()).containsEntry("error", "store_unavailable");
    }

    @Test
    void theHandlerIsMappedToConnectionAndTransactionStartFailures() throws Exception {
        ExceptionHandler mapping = ApiErrors.class.getDeclaredMethod("storeUnavailable", RuntimeException.class)
                .getAnnotation(ExceptionHandler.class);
        assertThat(mapping.value()).contains(DataAccessResourceFailureException.class, CannotCreateTransactionException.class);
    }
}
