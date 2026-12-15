package dev.mahindra.tenantforge.web;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;

/** Small JSON error bodies written directly from filters (before Spring MVC is involved). */
public final class Problems {

    private Problems() {
    }

    public static void write(HttpServletResponse response, int status, String error, String detail) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + escape(error) + "\",\"detail\":\"" + escape(detail) + "\"}");
    }

    /** Postgres unreachable (or no pooled connection in time): temporary, so 503 with Retry-After instead of a 500. */
    public static void storeUnavailable(HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", "2");
        write(response, 503, "store_unavailable", "A backing store is unreachable, try again shortly");
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
