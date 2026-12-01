/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.core.filters;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Access log + Micrometer timer with the real servlet path.
 * <p>
 * Spring Boot's default {@code http_server_requests_*} tags Jersey/JAX-RS calls as {@code uri="UNKNOWN"}, so Grafana
 * BPM panels filtered on {@code accounttransfers} stayed empty. This filter records
 * {@code fineract.http.server.requests} with a normalized URI for Prometheus/Grafana.
 */
@RequiredArgsConstructor
@Slf4j
public class RequestResponseFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        final long started = System.currentTimeMillis();
        log.debug("Received request: [{}], [{}]", request.getMethod(), request.getRequestURI());
        try {
            filterChain.doFilter(request, response);
        } finally {
            final long durationMs = System.currentTimeMillis() - started;
            if (shouldLogAccess(request)) {
                final String flow = request.getHeader("X-Business-Flow");
                final String step = request.getHeader("X-Business-Step");
                final String domain = classifyDomain(request.getRequestURI(), flow);
                // Prefix [loan]|[transfer]|[savings]|… — một pod vẫn grep được từng luồng
                log.info("[{}] HTTP {} {} status={} durationMs={} flow={} step={}", domain, request.getMethod(), request.getRequestURI(),
                        response.getStatus(), durationMs, flow, step);
                if (techDetailEnabled()) {
                    final String qs = StringUtils.abbreviate(StringUtils.defaultString(request.getQueryString()), 120);
                    log.info("[tech] {} {} qs={} contentLength={} status={} durationMs={} domain={}", request.getMethod(),
                            normalizeUri(request.getRequestURI()), qs, request.getContentLengthLong(), response.getStatus(), durationMs,
                            domain);
                }
                recordHttpMetric(request, response, durationMs, flow, domain);
            }
            log.debug("Sent response: [{}] for [{}], [{}]", response.getStatus(), request.getMethod(), request.getRequestURI());
        }
    }

    /** Env FINERACT_LOG_TECH_DETAIL=true|1 — technical line without dumping body/SQL. */
    private static boolean techDetailEnabled() {
        final String v = System.getenv("FINERACT_LOG_TECH_DETAIL");
        if (v == null) {
            return false;
        }
        return "1".equals(v) || "true".equalsIgnoreCase(v) || "yes".equalsIgnoreCase(v);
    }

    private static void recordHttpMetric(HttpServletRequest request, HttpServletResponse response, long durationMs, String flow,
            String domain) {
        try {
            final int status = response.getStatus();
            final String uri = normalizeUri(request.getRequestURI());
            final String outcome = outcomeFor(status);
            final String flowTag = StringUtils.isNotBlank(flow) ? flow : "none";
            Timer.builder("fineract.http.server.requests") //
                    .description("HTTP requests with real servlet path (Jersey-safe)") //
                    .tag("method", request.getMethod()) //
                    .tag("uri", uri) //
                    .tag("status", Integer.toString(status)) //
                    .tag("outcome", outcome) //
                    .tag("flow", flowTag) //
                    .tag("domain", domain) //
                    .tag("application", "fineract") //
                    .register(Metrics.globalRegistry) //
                    .record(durationMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.debug("Skip fineract.http.server.requests metric: {}", e.toString());
        }
    }

    /**
     * Map path / X-Business-Flow → short domain label for log grep & metric tag.
     * One pod, many streams: kubectl logs … | grep '\[loan\]'
     */
    static String classifyDomain(String requestUri, String flow) {
        final String f = flow == null ? "" : flow.toLowerCase();
        if (f.startsWith("bpm.loan") || f.contains("loan.")) {
            return "loan";
        }
        if (f.startsWith("txn.transfer") || f.contains("transfer")) {
            return "transfer";
        }
        if (f.startsWith("txn.deposit") || f.startsWith("txn.withdraw") || f.contains("savings")) {
            return "savings";
        }
        if (f.startsWith("bpm.client") || f.contains("onboard")) {
            return "client";
        }
        final String p = requestUri == null ? "" : requestUri.toLowerCase();
        if (p.contains("/accounttransfers") || p.contains("/standinginstructions")) {
            return "transfer";
        }
        if (p.contains("/loans")) {
            return "loan";
        }
        if (p.contains("/savingsaccounts") || p.contains("/savingsproducts")) {
            return "savings";
        }
        if (p.contains("/clients")) {
            return "client";
        }
        if (p.contains("/journalentries") || p.contains("/glaccounts") || p.contains("/accounting")) {
            return "accounting";
        }
        return "http";
    }

    /** Collapse /api/v1/... and replace numeric/UUID segments to keep cardinality low. */
    static String normalizeUri(String requestUri) {
        if (StringUtils.isBlank(requestUri)) {
            return "UNKNOWN";
        }
        String path = requestUri;
        final int apiIdx = path.indexOf("/api/");
        if (apiIdx >= 0) {
            path = path.substring(apiIdx);
        }
        path = path.replaceAll("/\\d+", "/{id}");
        path = path.replaceAll("/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "/{id}");
        if (path.length() > 160) {
            path = path.substring(0, 160);
        }
        return path;
    }

    private static String outcomeFor(int status) {
        if (status >= 200 && status < 400) {
            return "SUCCESS";
        }
        if (status >= 400 && status < 500) {
            return "CLIENT_ERROR";
        }
        if (status >= 500) {
            return "SERVER_ERROR";
        }
        return "UNKNOWN";
    }

    private static boolean shouldLogAccess(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        return !(path.contains("/actuator") || path.contains("/prometheus") || path.endsWith("/health"));
    }
}
