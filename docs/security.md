# Security

## Inbound payment API

The active Spring profile selects one of two explicit security modes:

- `local`: stateless HTTP Basic with one in-memory `PAYMENT_CLIENT` user. Set `PAYMENT_LOCAL_API_USERNAME` and `PAYMENT_LOCAL_API_PASSWORD`; both are required. No committed password fallback exists.
- Any non-local profile: stateless OAuth2 Resource Server JWT validation using the issuer configured by `PAYMENT_JWT_ISSUER_URI` and the required audience configured by `PAYMENT_JWT_AUDIENCE`. Spring discovers the issuer's JWKS and verifies signatures, issuer and timestamps; an expiration claim and the configured audience are mandatory. Spring's default timestamp validator allows 60 seconds of clock skew and checks `nbf` when present. `POST /api/payments` requires `SCOPE_payments.write`; payment reads require `SCOPE_payments.read`.

The principal name is used as the idempotency client scope. Payment reads are constrained to payments associated with that scope. A payment ID alone does not grant access to another client's record.

The only unauthenticated application endpoint is `/actuator/health`, which hides health details. Other Actuator endpoints, including Prometheus, require authentication.

## Outbound provider connection

The payment client uses OAuth2 client credentials. Configure `MOCK_OAUTH_CLIENT_ID`, `MOCK_OAUTH_CLIENT_SECRET`, and `MOCK_OAUTH_TOKEN_URI` through the environment. Spring Security caches authorized clients and handles token expiration. The local mock provider's `/oauth/token` endpoint exists only in its `local` profile.

The `RestClient` accepts HTTPS provider URLs and keeps normal certificate verification enabled. This repository does not disable TLS verification. The local Compose network uses HTTP and must not be treated as a production transport.

`PAYMENT_PROVIDER_MAX_RESPONSE_BYTES` limits each payment creation and lookup response body to 65,536 bytes by default. It must be a positive integer less than 2,147,483,647. The client reads at most the configured limit plus one byte regardless of `Content-Length`, including chunked responses. An oversized or malformed payment response is not trusted: a create outcome remains ambiguous and is reconciled, while a lookup is retried subject to the attempt limit. This setting does not bound OAuth token responses.

## Manual reconciliation operations

An exhausted attempt becomes `MANUAL`; its payment remains `UNKNOWN`. After the database transaction commits, the service emits a structured warning with the internal payment UUID, attempt UUID, attempt number, outcome reason, and error code. It does not log the payment payload, provider token, or credentials. Restrict access to these logs and database records.

1. Alert on pending work and identify the internal UUIDs from the structured warning or the read-only query below. Use an authorized, access-controlled connection to the correct environment.
2. Consult the payment's history and, through an approved provider investigation channel, establish whether the provider processed the original transaction. Retrieve the provider reference only in that controlled workflow; do not copy it or payment details into public tickets or metrics.
3. Escalate unresolved cases to the payment operations owner. Do not resubmit a payment merely because its status is `UNKNOWN`: that can duplicate a charge. This example has no operator resolution endpoint or audited manual update procedure; use an organization-approved, reviewed remediation process before making any change.
4. Confirm the final provider and local outcomes agree, retain the required audit evidence, and monitor the pending gauge. Investigate scrape/database errors as well as a nonzero gauge.

```sql
SELECT p.id AS payment_internal_id, a.id AS reconciliation_attempt_id,
       a.attempt_number, a.completed_at, a.outcome, a.error_code
FROM payment_service.reconciliation_attempts a
JOIN payment_service.payments p ON p.id = a.payment_id
WHERE a.status = 'MANUAL' AND p.status = 'UNKNOWN'
ORDER BY a.completed_at;
```

The Micrometer gauge `payment.reconciliation.manual.pending` queries the shared database at scrape time; the counter `payment.reconciliation.exhausted` records committed exhaustion events per process. Example Prometheus rules follow; tune durations, labels, and notification routes for the deployment:

```yaml
groups:
  - name: payment-reconciliation
    rules:
      - alert: PaymentManualReconciliationPending
        expr: max by (application) (payment_reconciliation_manual_pending) > 0
        for: 10m
        labels:
          severity: warning
        annotations:
          summary: Payments require manual reconciliation
      - alert: PaymentReconciliationNewlyExhausted
        expr: sum by (application) (increase(payment_reconciliation_exhausted_total[10m])) > 0
        labels:
          severity: warning
        annotations:
          summary: Reconciliation attempts were exhausted
```

The gauge is shared-database state, so use `max` rather than summing replicas. The counter resets on process restart and is not durable; a restart between commit and scrape can lose an event. Alerts must not treat a missing or failed scrape as a zero backlog.

## Data and logs

- The demo stores synthetic order/payment identifiers and payment status; it does not accept or persist card data.
- Authorization headers and token values are not copied into logs.
- Retry logging emits only a retry attempt number and exception class.
- Correlation IDs are validated against a bounded character set before being echoed or placed in MDC.
- Metrics avoid payment/order/correlation IDs and other high-cardinality values.

## Local Compose boundary

Compose binds host ports to `127.0.0.1`, requires passwords/secrets from the environment, and explicitly activates `local`. The provider scenario-admin endpoint is unauthenticated but only registered in the provider's `local` profile; keep it on loopback and never deploy that profile publicly.

For non-local deployments, provide a trusted issuer, signing keys/JWKS, TLS termination, secret management, network policy, and a production token provider. Those infrastructure controls are outside this demo.
