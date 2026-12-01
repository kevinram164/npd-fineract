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
package org.apache.fineract.infrastructure.core.logging;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.fineract.infrastructure.core.filters.CorrelationHeaderFilter;
import org.slf4j.MDC;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Business transfer/deposit/withdraw logs (banking-demo style): one pretty line + one JSON event.
 * Appears in Fineract pod stdout → kubectl / Instana Logs with the same correlationId / trace_id MDC.
 */
@Slf4j
public final class BusinessTxnLogger {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private BusinessTxnLogger() {}

    public static void transferSuccess(final Long transferId, final BigDecimal amount, final String txnType, final Long fromClientId,
            final String fromClientName, final String fromAccountNo, final Long toClientId, final String toClientName,
            final String toAccountNo, final String note, final BigDecimal availableBalance) {
        emit("transfer", "SUCCESS", "transfer_success", transferId, amount, txnType, fromClientId, fromClientName, fromAccountNo,
                toClientId, toClientName, toAccountNo, note, availableBalance, null);
    }

    public static void transferFail(final BigDecimal amount, final String txnType, final Long fromClientId, final String fromClientName,
            final String fromAccountNo, final Long toClientId, final String toClientName, final String toAccountNo, final String note,
            final String error) {
        emit("transfer", "FAIL", "transfer_fail", null, amount, txnType, fromClientId, fromClientName, fromAccountNo, toClientId,
                toClientName, toAccountNo, note, null, error);
    }

    public static void depositSuccess(final Long txnId, final BigDecimal amount, final Long clientId, final String clientName,
            final String accountNo, final String note, final BigDecimal availableBalance) {
        emit("deposit", "SUCCESS", "deposit_success", txnId, amount, "DEPOSIT", null, null, null, clientId, clientName, accountNo, note,
                availableBalance, null);
    }

    public static void withdrawSuccess(final Long txnId, final BigDecimal amount, final Long clientId, final String clientName,
            final String accountNo, final String note, final BigDecimal availableBalance) {
        emit("withdraw", "SUCCESS", "withdraw_success", txnId, amount, "WITHDRAW", clientId, clientName, accountNo, null, null, null, note,
                availableBalance, null);
    }

    public static void depositFail(final BigDecimal amount, final Long clientId, final String clientName, final String accountNo,
            final String note, final String error) {
        emit("deposit", "FAIL", "deposit_fail", null, amount, "DEPOSIT", null, null, null, clientId, clientName, accountNo, note, null,
                error);
    }

    public static void withdrawFail(final BigDecimal amount, final Long clientId, final String clientName, final String accountNo,
            final String note, final String error) {
        emit("withdraw", "FAIL", "withdraw_fail", null, amount, "WITHDRAW", clientId, clientName, accountNo, null, null, null, note, null,
                error);
    }

    public static void clientCreateSuccess(final Long clientId, final String clientName, final String accountNo) {
        emitDomain("client", "SUCCESS", "client_create_success", "CREATE", null, null, clientId, clientName, accountNo, null, null, null);
    }

    public static void clientCreateFail(final String clientName, final String error) {
        emitDomain("client", "FAIL", "client_create_fail", "CREATE", null, null, null, clientName, null, null, null, error);
    }

    public static void loanApplySuccess(final Long loanId, final Long clientId, final String clientName, final BigDecimal principal,
            final String note) {
        emitDomain("loan", "SUCCESS", "loan_apply_success", "APPLY", loanId, null, clientId, clientName, null, principal, note, null);
    }

    public static void loanApproveSuccess(final Long loanId, final Long clientId, final String clientName, final BigDecimal principal,
            final String note) {
        emitDomain("loan", "SUCCESS", "loan_approve_success", "APPROVE", loanId, null, clientId, clientName, null, principal, note, null);
    }

    public static void loanDisburseSuccess(final Long loanId, final Long txnId, final Long clientId, final String clientName,
            final BigDecimal amount, final String note) {
        emitDomain("loan", "SUCCESS", "loan_disburse_success", "DISBURSE", loanId, txnId, clientId, clientName, null, amount, note, null);
    }

    public static void loanRepaySuccess(final Long loanId, final Long txnId, final Long clientId, final String clientName,
            final BigDecimal amount, final String note) {
        emitDomain("loan", "SUCCESS", "loan_repay_success", "REPAY", loanId, txnId, clientId, clientName, null, amount, note, null);
    }

    public static void loanRepayFail(final Long loanId, final Long clientId, final String clientName, final BigDecimal amount,
            final String note, final String error) {
        emitDomain("loan", "FAIL", "loan_repay_fail", "REPAY", loanId, null, clientId, clientName, null, amount, note, error);
    }

    /**
     * Client / loan BPM-style events (pretty + JSON). Reuses transfer-style MDC corr/trace/flow headers.
     */
    private static void emitDomain(final String channel, final String outcome, final String event, final String txnType, final Long loanId,
            final Long txnId, final Long clientId, final String clientName, final String accountNo, final BigDecimal amount,
            final String note, final String error) {

        final String party = partyLabel(clientName, accountNo);
        final String amountFmt = amount != null ? formatAmount(amount) : null;
        final String notePart = StringUtils.isNotBlank(note) ? note : "-";

        // [loan] SUCCESS repay id=556 150.000đ | Name loan=8899 | note
        // [client] SUCCESS create id=4001 | Name 000000001 | -
        final StringBuilder pretty = new StringBuilder();
        pretty.append('[').append(channel).append("] ").append(outcome);
        if (StringUtils.isNotBlank(txnType)) {
            pretty.append(' ').append(txnType.toLowerCase());
        }
        if (txnId != null) {
            pretty.append(" id=").append(txnId);
        } else if ("client".equals(channel) && clientId != null) {
            pretty.append(" id=").append(clientId);
        } else if (loanId != null) {
            pretty.append(" loan=").append(loanId);
        }
        if (amountFmt != null) {
            pretty.append(' ').append(amountFmt);
        }
        pretty.append(" | ");
        if (StringUtils.isNotBlank(party)) {
            pretty.append(party);
            // repay/disburse already printed id=txn — add loan= for grep
            if (loanId != null && txnId != null) {
                pretty.append(" loan=").append(loanId);
            }
        } else if (loanId != null && txnId != null) {
            pretty.append("loan=").append(loanId);
        } else if (StringUtils.isBlank(party) && clientId == null && loanId == null) {
            pretty.append('?');
        } else if (StringUtils.isBlank(party) && loanId == null && clientId != null) {
            pretty.append("client=").append(clientId);
        }
        pretty.append(" | ").append(notePart);
        if (StringUtils.isNotBlank(error)) {
            pretty.append(" — ").append(error);
        }

        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("ts", Instant.now().toString());
        json.put("event", event);
        json.put("service", "fineract-server");
        json.put("business_domain", "fineract");
        json.put("outcome", outcome.toLowerCase());
        json.put("status", outcome);
        json.put("txn_type", txnType);
        json.put("channel", channel);
        if (loanId != null) {
            json.put("loan_id", loanId);
        }
        if (txnId != null) {
            json.put("txn_id", txnId);
        }
        if (clientId != null) {
            json.put("client_id", clientId);
            json.put("to_client_id", clientId);
        }
        if (StringUtils.isNotBlank(clientName)) {
            json.put("client_name", clientName);
            json.put("to_client_name", clientName);
        }
        if (StringUtils.isNotBlank(accountNo)) {
            json.put("account_no", accountNo);
            json.put("to_account_masked", maskAccount(accountNo));
        }
        if (amount != null) {
            json.put("amount", amount);
            json.put("amount_fmt", amountFmt);
        }
        if (StringUtils.isNotBlank(note)) {
            json.put("note", note);
            json.put("client_ref", note);
        }
        if (StringUtils.isNotBlank(error)) {
            json.put("error", error);
        }
        putObservability(json);

        log.info("{}", pretty);
        log.info("{}", GSON.toJson(json));
    }

    private static void emit(final String channel, final String outcome, final String event, final Long id, final BigDecimal amount,
            final String txnType, final Long fromClientId, final String fromClientName, final String fromAccountNo, final Long toClientId,
            final String toClientName, final String toAccountNo, final String note, final BigDecimal availableBalance, final String error) {

        final String fromLabel = partyLabel(fromClientName, fromAccountNo);
        final String toLabel = partyLabel(toClientName, toAccountNo);
        final String amountFmt = formatAmount(amount);
        final String notePart = StringUtils.isNotBlank(note) ? note : "-";

        final StringBuilder pretty = new StringBuilder();
        pretty.append('[').append(channel).append("] ").append(outcome);
        if (id != null) {
            pretty.append(" id=").append(id);
        }
        if (StringUtils.isNotBlank(txnType)) {
            pretty.append(' ').append(txnType);
        }
        pretty.append(' ').append(amountFmt);
        if (StringUtils.isNotBlank(fromLabel) || StringUtils.isNotBlank(toLabel)) {
            pretty.append(" | ");
            if ("deposit".equals(channel)) {
                pretty.append("→ ").append(StringUtils.defaultIfBlank(toLabel, "?"));
            } else if ("withdraw".equals(channel)) {
                pretty.append("← ").append(StringUtils.defaultIfBlank(fromLabel, "?"));
            } else {
                pretty.append(StringUtils.defaultIfBlank(fromLabel, "?")).append(" → ").append(StringUtils.defaultIfBlank(toLabel, "?"));
            }
        }
        pretty.append(" | ").append(notePart);
        if (StringUtils.isNotBlank(error)) {
            pretty.append(" — ").append(error);
        }

        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("ts", Instant.now().toString());
        json.put("event", event);
        json.put("service", "fineract-server");
        json.put("business_domain", "fineract");
        json.put("outcome", outcome.toLowerCase());
        json.put("status", outcome);
        json.put("txn_type", txnType);
        json.put("channel", channel);
        if (id != null) {
            json.put("transfer_id", id);
            json.put("txn_id", id);
        }
        if (amount != null) {
            json.put("amount", amount);
            json.put("amount_fmt", amountFmt);
        }
        if (fromClientId != null) {
            json.put("from_client_id", fromClientId);
        }
        if (StringUtils.isNotBlank(fromClientName)) {
            json.put("from_client_name", fromClientName);
        }
        if (StringUtils.isNotBlank(fromAccountNo)) {
            json.put("from_account_no", fromAccountNo);
            json.put("from_account_masked", maskAccount(fromAccountNo));
        }
        if (toClientId != null) {
            json.put("to_client_id", toClientId);
        }
        if (StringUtils.isNotBlank(toClientName)) {
            json.put("to_client_name", toClientName);
        }
        if (StringUtils.isNotBlank(toAccountNo)) {
            json.put("to_account_no", toAccountNo);
            json.put("to_account_masked", maskAccount(toAccountNo));
        }
        if (StringUtils.isNotBlank(note)) {
            json.put("note", note);
            json.put("client_ref", note);
        }
        if (availableBalance != null) {
            json.put("available", availableBalance);
        }
        if (StringUtils.isNotBlank(error)) {
            json.put("error", error);
        }
        putObservability(json);

        log.info("{}", pretty);
        log.info("{}", GSON.toJson(json));
    }

    private static void putObservability(final Map<String, Object> json) {
        final String corr = MDC.get(CorrelationHeaderFilter.CORRELATION_ID_KEY);
        if (StringUtils.isNotBlank(corr)) {
            json.put("correlation_id", corr);
        }
        final String trace = firstNonBlank(MDC.get("trace_id"), MDC.get("traceId"));
        if (StringUtils.isNotBlank(trace)) {
            json.put("trace_id", trace);
        }
        final String flow = requestHeader("X-Business-Flow");
        if (StringUtils.isNotBlank(flow)) {
            json.put("business_flow", flow);
            json.put("path_hint", flow);
        }
        final String step = requestHeader("X-Business-Step");
        if (StringUtils.isNotBlank(step)) {
            json.put("business_step", step);
        }
    }

    private static String partyLabel(final String name, final String accountNo) {
        if (StringUtils.isBlank(name) && StringUtils.isBlank(accountNo)) {
            return "";
        }
        if (StringUtils.isBlank(accountNo)) {
            return StringUtils.defaultString(name);
        }
        if (StringUtils.isBlank(name)) {
            return accountNo;
        }
        return name + " " + accountNo;
    }

    private static String formatAmount(final BigDecimal amount) {
        if (amount == null) {
            return "?";
        }
        // 73516 → 73.516đ (banking-demo style, dot thousands)
        final long v = amount.longValue();
        final String grouped = String.format("%,d", v).replace(',', '.');
        return grouped + "đ";
    }

    static String maskAccount(final String accountNo) {
        if (StringUtils.isBlank(accountNo)) {
            return "****";
        }
        final String a = accountNo.trim();
        if (a.length() <= 6) {
            return "****" + a.substring(Math.max(0, a.length() - 2));
        }
        return a.substring(0, 4) + "****" + a.substring(a.length() - 2);
    }

    private static String requestHeader(final String name) {
        try {
            final var attrs = RequestContextHolder.getRequestAttributes();
            if (attrs instanceof ServletRequestAttributes sra) {
                final HttpServletRequest req = sra.getRequest();
                return req != null ? req.getHeader(name) : null;
            }
        } catch (Exception ignored) {
            // non-request thread
        }
        return null;
    }

    private static String firstNonBlank(final String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (StringUtils.isNotBlank(v)) {
                return v;
            }
        }
        return null;
    }
}
