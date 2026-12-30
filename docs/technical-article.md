---
title: "Designing Resilient Third-Party Integrations with Spring Boot: Beyond Retries and Circuit Breakers"
published: false
description: "A source-grounded engineering case study of timeouts, idempotency, UNKNOWN outcomes, durable reconciliation, and failure testing in a Spring Boot payment integration."
tags: java, springboot, architecture, reliability
---

# Designing Resilient Third-Party Integrations with Spring Boot: Beyond Retries and Circuit Breakers

## 1. Introduction: a timeout is not a payment result

Imagine a customer submits a payment for €40. The API returns a timeout after waiting for the provider. The payment provider has already received the request, charged the account, and stored the result. The provider then loses or delays the response. The customer sees no result and retries with the same or a new intent.

This is not merely a slow request. It is an uncertain side effect. The service cannot infer whether the provider accepted the payment, whether it will accept it after the retry, or whether it returned no result because the first request never reached it.

A retry policy can repeat the HTTP call. A circuit breaker can stop attempts after repeated failures. Neither policy can establish the result of an ambiguous payment. The more useful design question is:

> **What can the service safely conclude, what must it persist, and how can it recover when that answer is unknown?**

This article presents a reference Spring Boot payment integration built around that question. The `payment-service` owns the API and local payment record. A `mock-payment-provider` models provider-side persistence and idempotency. PostgreSQL, state history, a reconciliation worker, and failure tests provide the surrounding evidence.

The implementation demonstrates bounded retries, conditional `Retry-After` handling, a Resilience4j circuit breaker and bulkhead, stable idempotency keys, explicit `UNKNOWN` outcomes, and durable reconciliation. It is a small reference implementation, not a proof of production readiness or exactly-once distributed processing.

## 2. The engineering problem

A timeout hides several possible histories:

- The request never reached the provider.
- The provider received it but did not process it.
- The provider processed it and lost the response.
- The provider is still processing while the caller gives up.

Duplicate requests create a second problem. A mobile application, API gateway, or scheduled worker may retry the same logical operation. If the provider creates a new payment for each retry, transport recovery becomes a business-level incident.

The same uncertainty can span a restart. A provider may commit successfully, while `payment-service` restarts after receiving the response but before persisting `SUCCESS`. A robust design therefore needs both:

1. A local record that distinguishes confirmed and uncertain outcomes.
2. A recovery path that rechecks provider state without blindly creating another payment.

The reference architecture is deliberately synchronous: the API waits for a bounded provider call, then returns a state or an accepted response. The architecture creates room for an asynchronous command or outbox in a higher-volume system, but it is not an implementation of that pattern.

## 3. Reference architecture

The system consists of two Spring Boot applications and two PostgreSQL schemas:

- `payment-service` exposes the REST API, authenticates callers, persists payments and state history, calls the provider, and runs reconciliation.
- `mock-payment-provider` exposes create and lookup APIs and maintains independent provider-side idempotency and payment state.

The applications communicate over HTTP. They do not share Java classes or participate in one database transaction.

```mermaid
flowchart LR
    C["API client"] -->|"POST /api/payments"| API["Spring Boot payment-service"]
    API --> SEC["Security: Basic locally, JWT elsewhere"]
    API --> LOCAL[("PostgreSQL payment_service<br/>payments, idempotency,<br/>history, reconciliation")]
    API --> RES["Operation deadline<br/>Retry, breaker, bulkhead"]
    RES -->|"OAuth2 client credentials<br/>create with stable idempotency key"| P["Mock provider API"]
    P --> PDO[("PostgreSQL mock_provider<br/>provider payments")]
    API --> W["Scheduled reconciliation worker"]
    W --> LOCAL
    W -->|"Read-only lookup by transaction reference"| P
    W --> OBS["Metrics, logs,<br/>correlation and trace IDs"]
    API --> OBS
```

The API first registers or replays the local request using a caller-scoped idempotency key. It then changes `CREATED -> PROCESSING`, calls the provider outside the short database transaction, and persists a final or uncertain state together with its state history.

Network I/O is outside the transaction used to create, claim, or update a payment. This avoids holding a database transaction open during HTTP latency. It also means provider state and local state cannot be committed atomically.

## 4. Bounded calls and retry policy

Resilient HTTP behavior starts with explicit budgets. The default configuration includes:

- A five-second overall operation deadline.
- A one-second provider connection timeout.
- A two-second provider response timeout.
- A separate OAuth token response timeout.

The deadline is monotonic. Before another retry, the service asks whether enough remaining time exists for a minimum attempt plus the proposed delay. This prevents a retry loop from consuming the entire caller budget after no useful response can be produced.

Create-payment retries are bounded to three attempts total, including the first. Transport failures and `5xx` responses are retryable. Backoff starts at 100 ms, grows exponentially, caps at one second, and adds 20% jitter. A `429` is retried only when `Retry-After` parses as a delta-seconds or RFC 1123 value, remains within two seconds, and fits the remaining deadline. Missing, invalid, or too-long values are not retried. Apache HttpClient automatic retries are disabled so the application remains owner of retry decisions.

The retry admission code is a representative source example:

```java
RetryConfig retryConfig = RetryConfig.<ProviderHttpResponse>custom()
        .maxAttempts(maxAttempts)
        .intervalBiFunction((attempt, outcome) -> {
            Throwable exception = outcome.isLeft() ? outcome.getLeft() : null;
            if (exception instanceof RetryableProviderResponseException responseException
                    && responseException.retryAfter() != null) {
                return responseException.retryAfter().toMillis();
            }
            return backoffPolicy.delay(attempt).toMillis();
        })
        .retryOnException(exception -> {
            if (!isRetryable(exception)) {
                return false;
            }
            Duration wait = exception instanceof RetryableProviderResponseException responseException
                    && responseException.retryAfter() != null
                    ? responseException.retryAfter()
                    : backoffPolicy.maximumDelay();
            return deadline.remaining().compareTo(minimumAttemptBudget.plus(wait)) > 0;
        })
        .build();
```

The key detail is not the code's size. It is the policy boundary: retries must be both retryable and deadline-safe.

### Ordering: bulkhead, breaker, then retry

Resilience4j decorators have a deliberately visible order:

1. The no-wait semaphore bulkhead admits at most ten concurrent provider operations.
2. The circuit breaker wraps the logical provider operation.
3. The retry policy wraps individual HTTP attempts inside that logical operation.

A `BulkheadFullException` is rejected before provider I/O. An exhausted retry sequence is then observed by the circuit breaker as one logical failed call, not as several independent user calls. This matters when interpreting breaker thresholds and metrics.

The breaker uses a 10-call sliding window, requires five calls before evaluating the failure rate, opens at 50% failures, remains open for ten seconds, and permits three half-open probes. These are sample defaults that need workload-specific tuning.

## 5. Idempotency is a contract at two boundaries

The implementation protects duplicate effects at two scopes:

- **API boundary:** caller identity, operation, and idempotency key identify the local request; a request fingerprint is stored.
- **Provider boundary:** the provider scopes its key by merchant and compares the stored fingerprint.

At the API, matching key and payload replay the existing payment. A key reused with different content returns a conflict. A database uniqueness constraint plus a race-resolution path handle concurrent registration. The provider performs the same form of replay-or-conflict check independently.

```java
private ProviderPaymentSubmission replayOrReject(
        ProviderPaymentEntity existing, String fingerprint) {
    if (!existing.getRequestFingerprint().equals(fingerprint)) {
        throw new ProviderIdempotencyConflictException(
                "Idempotency-Key was already used with a different request");
    }
    return toSubmission(existing, true, false);
}
```

No atomic transaction links these two boundaries. Therefore, idempotency is a mitigation, not proof of exactly-once distributed execution. A real provider contract must also define key scope, retention, fingerprint fields, concurrent behavior, and whether a timeout replay returns the original outcome.

## 6. Model uncertainty explicitly

The local state machine accepts only documented transitions:

```java
transitions.put(PaymentStatus.CREATED, EnumSet.of(PaymentStatus.PROCESSING));
transitions.put(PaymentStatus.PROCESSING,
        EnumSet.of(PaymentStatus.CREATED, PaymentStatus.SUCCESS,
                PaymentStatus.FAILED, PaymentStatus.UNKNOWN));
transitions.put(PaymentStatus.UNKNOWN,
        EnumSet.of(PaymentStatus.SUCCESS, PaymentStatus.FAILED));
```

`SUCCESS` and `FAILED` are terminal. `UNKNOWN` is an unresolved state that can later move only to success or failure after reconciliation confirms valid provider evidence.

When the create call times out, loses a response, or returns an invalid protocol result, the service persists `UNKNOWN` and returns HTTP 202 (`ACCEPTED`). A confirmed provider success or a valid `422` decline becomes terminal success or failure. A 429 that is unsafe to retry, as well as bulkhead or other call-admission failures, follows the implementation's existing outcome rules rather than being silently marked success.

API consumers must therefore treat accepted as **incomplete information**, not as proof of payment. They need status lookup or an event-based notification model to discover the eventual result.

## 7. Reconcile instead of retrying blindly

For an ambiguous payment, reconciliation performs a read-only provider lookup using the transaction reference already assigned locally. It does not issue a second create request.

The reconciliation flow is shown below:

```mermaid
sequenceDiagram
    participant W as Reconciliation worker
    participant DB as PostgreSQL
    participant P as Mock provider

    W->>DB: Claim due attempt with SKIP LOCKED
    DB-->>W: PENDING or expired IN_PROGRESS claim + lease token
    W->>P: GET payment by transaction reference
    alt Valid SUCCESS
        W->>DB: Check claim token and lease; set SUCCESS
    else Valid FAILED
        W->>DB: Check claim token and lease; set FAILED
    else 404, 429, 5xx, invalid, or transport failure
        W->>DB: Check claim token and lease; schedule bounded retry
    else Permanent or exhausted lookup
        W->>DB: Mark attempt MANUAL; retain UNKNOWN
    end
```

The due-row claim uses PostgreSQL row locking:

```sql
SELECT *
FROM payment_service.reconciliation_attempts
WHERE (status = 'PENDING' AND scheduled_at <= :now)
   OR (status = 'IN_PROGRESS' AND lease_expires_at <= :now)
ORDER BY scheduled_at, id
LIMIT :batchSize
FOR UPDATE SKIP LOCKED
```

`SKIP LOCKED` allows multiple workers to claim different rows instead of waiting behind already-claimed work. The writer assigns a fresh UUID claim token and a lease, defaulting to ten seconds, in a short transaction. Provider I/O happens after the lease is assigned.

Resolution is fenced: completion verifies that the attempt still has the matching token and that `lease_expires_at` remains in the future. If the lease expired or a newer worker reclaimed the row, the old worker cannot update the payment or schedule another result.

A retry schedules a new reconciliation attempt. The default maximum is eight attempts, with one-second polling, bounded exponential retry delay capped at 30 seconds, 20% jitter, and a maximum honored `Retry-After` delay of 30 seconds. A 404 is also scheduled for retry because provider state may not yet be visible. Exhausted attempts move to `MANUAL`; the payment remains `UNKNOWN` for investigation.

### Recovering stale processing payments

The worker also checks stale `PROCESSING` records. At startup or on schedule, it considers records stale when `updated_at` is older than the current time minus the operation timeout and reconciliation lease. The implementation then changes a stale record to `UNKNOWN` and creates reconciliation work when the state-machine transition is valid.

The recovered payment's `updated_at` is used as `recoveredAt`; that timestamp becomes the `changed_at` history value and can seed the reconciliation attempt's initial `scheduled_at`. This is crash recovery metadata, not a claim that the provider did or did not process the payment.

## 8. Architecture decision trade-offs

| Decision | Benefit | Cost or limitation | Why this reference chooses it |
|---|---|---|---|
| Synchronous `RestClient` | Simple request/response flow and Spring integration | Occupies a request thread while waiting; limited to a bounded call | Keeps the reference understandable and testable |
| Database-backed idempotency | Survives restarts; uniqueness arbitrates concurrent requests | Two databases may not atomically agree | Explicitly separates local and provider idempotency boundaries |
| Explicit `UNKNOWN` state | Prevents false success and preserves uncertainty | Accepted responses require consumer-side polling or events | Correct handling is more important than presenting a false terminal result |
| Durable reconciliation | Survives worker restarts and coordinates multiple workers | Adds leases, retries, stale-work recovery, and manual handling | Turns ambiguous outcomes into durable follow-up work |
| `SKIP LOCKED` plus claim tokens | Distributes work and fences stale workers | Requires PostgreSQL semantics and clock-safe timestamp handling | Scales in-process workers without holding database locks during HTTP calls |
| Retrying create calls | Recovers transient transport and server failures | May duplicate provider effects unless key semantics are strong | Reuses one caller idempotency key and bounds attempts/deadline |
| Circuit breaker plus bulkhead | Limits repeated failures and concurrent load | Defaults must be tuned; neither prevents provider-side side effects | Separates failure admission from concurrency capacity |

## 9. Security, observability, and response bounds

The local profile uses HTTP Basic authentication with configured credentials. Non-local profiles use Spring Security's OAuth2 Resource Server with JWT issuer/signature and timestamp validation, required expiry, audience validation, and `payments.write` / `payments.read` scopes. Provider calls use OAuth2 client credentials.

These are implemented configuration paths, not production identity advice. Deployment still requires real issuers, secrets, TLS, key rotation, identity-provider configuration, and network controls.

The API scopes payment lookup and idempotency by authenticated client. Provider payment create and lookup bodies are bounded to 65,536 bytes by default while reading. Oversized or malformed create responses become ambiguous; reconciliation does not accept oversized or malformed lookup evidence. OAuth token response bodies are not covered by this create/lookup bound.

Observability uses Micrometer metrics plus correlation and trace context. The API and worker expose operation outcomes, retries, circuit-breaker state, reconciliation duration, and status transitions. Unknown payments can emit a structured warning after the database transaction commits. Warning data includes internal identifiers, attempt number, reason, and error code—not credentials or request payload.

Alert routing, dashboards, operator ownership, retention, and an audited manual-resolution process remain deployment concerns. The reference does not provide a production operator queue.

## 10. What the tests verify

The test suites cover behavior at several levels:

- Retry and breaker tests cover transient `5xx`, deadline-aware retry, bounded `Retry-After`, open-circuit rejection, three successful half-open probes, and bulkhead rejection.
- API tests cover key replay and payload conflict, concurrent duplicate requests, provider decline, rate limits, lost responses, oversized responses, reconciliation attempts, and low-cardinality metrics.
- Restart and concurrency tests use PostgreSQL Testcontainers to verify stale payment recovery, worker concurrency, expired-lease reclamation, and fencing.
- JWT tests cover valid claims and rejection of invalid signature, audience, issuer, expiration, and not-before claims.
- Provider tests verify provider persistence, replay, conflict, and concurrent duplicate handling.

The full Maven verification run recorded in `publication-evidence.md` passed: **57 tests, zero failures, zero errors, and zero skipped**—46 in `payment-service` and 11 in `mock-payment-provider`.

These results establish that the named cases passed in that run. They do not provide a throughput benchmark, production reliability estimate, or security certification.

One naming detail matters: the mock provider's `CONNECTION_FAILURE` mode returns HTTP 502; it is not a literal TCP socket failure. Separate WireMock tests exercise lost or empty responses and the resulting ambiguous outcome.

## 11. Production limitations

This reference favors explicit state over infrastructure complexity, but it does not solve every distributed-system concern:

- PostgreSQL provides durable state and coordination, but its availability becomes part of the integration.
- The provider and database are not in one transaction.
- Provider idempotency semantics remain a contract between this service and the remote system.
- Manual reconciliation lacks an audited operator endpoint or queue.
- The JWT profile lacks deployment-specific issuer configuration, secret management, and TLS policy.
- Dashboards and alert thresholds are examples rather than a complete operations package.
- The API is synchronous and can become thread-bound under slow provider calls.

Before production, tune with measured provider behavior and caller deadlines. Define ownership for manual cases. Validate provider replay semantics. Add an asynchronous command/outbox if the request volume or latency requires it. Test database, identity-provider, and provider outages in the intended environment.

## 12. Conclusion: preserve correctness when the outcome is uncertain

Retries and circuit breakers are valuable, but neither should be allowed to invent certainty. When a provider response disappears, the service may not know whether the side effect occurred.

A safer payment integration combines bounded timeouts and retries, stable idempotency, explicit `UNKNOWN` state, durable reconciliation, and lease-fenced recovery. It returns accepted when evidence is incomplete, persists that uncertainty, and rechecks provider state through a lookup instead of issuing another create call by default.

The practical goal is not only to handle provider failures. It is to preserve transaction correctness when the provider's outcome is uncertain. Make that uncertainty visible in the state model, API contract, persistence, tests, metrics, and operations—and be precise about the guarantees your implementation actually provides.

## Further reading

- [Spring Boot Reference Documentation](https://docs.spring.io/spring-boot/reference/)
- [Spring Security OAuth2 Resource Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/)
- [Spring Security OAuth2 Client](https://docs.spring.io/spring-security/reference/servlet/oauth2/client/)
- [Spring Framework REST clients](https://docs.spring.io/spring-framework/reference/integration/rest-clients.html)
- [Resilience4j documentation](https://resilience4j.readme.io/)
- [PostgreSQL documentation](https://www.postgresql.org/docs/)
- [PostgreSQL `SKIP LOCKED`](https://www.postgresql.org/docs/current/sql-select.html#SQL-SKIP-LOCKED)
- [Micrometer documentation](https://docs.micrometer.io/)
- [OpenTelemetry documentation](https://opentelemetry.io/docs/)
- [Testcontainers for Java](https://java.testcontainers.org/)
- [WireMock documentation](https://wiremock.org/docs/)
