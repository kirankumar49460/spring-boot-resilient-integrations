# Resilience patterns

## Effective configuration

| Concern | Current default | Behavior |
|---|---:|---|
| Connection timeout | `1s` | Apache HttpClient 5 connection timeout |
| Provider response timeout | `2s` | Bounds how long the client waits for a provider response |
| Token response timeout | `1s` | Separate client-credentials request timeout |
| Overall payment operation | `5s` | Deadline begins at the payment controller and constrains retries |
| Retry attempts | `3` maximum, including initial attempt | Transport failures, 5xx, and bounded 429 `Retry-After`; same provider key on every POST attempt |
| Retry delay | `100ms` initial, `1s` maximum | Exponential backoff with 20% jitter; bounded by the overall operation deadline |
| Maximum provider `Retry-After` | `2s` | Accepts delta-seconds and HTTP-date values; larger or invalid values do not trigger a retry |
| Circuit breaker | 10-call window, 5 minimum calls, 50% failure threshold, 10s open | Counts one final operation failure after retry exhaustion |
| Half-open probes | `3` permitted calls | Breaker closes when all permitted recovery probes succeed |
| Bulkhead | 10 concurrent provider operations, zero wait | Semaphore bulkhead wraps the complete retry/circuit-breaker operation |
| Reconciliation | 1s poll, 8 durable attempts, 10s lease | Exponential-jitter scheduling, 30s max delay, stale-lease recovery, then manual investigation |

Values can be overridden with the corresponding `PAYMENT_*` environment variables in `application.properties`.

## Retry and idempotency

`ProviderCallResilience` retries `ResourceAccessException`, HTTP 5xx responses, and HTTP 429 only when `Retry-After` is valid, no greater than the configured maximum, and the remaining operation deadline can fit both the delay and another provider attempt. Delta-seconds and RFC 1123 HTTP-date values are supported. Each POST retry uses the original durable `Idempotency-Key`; the mock provider enforces uniqueness by merchant and key and rejects payload changes. Apache HttpClient automatic retries are disabled so retries remain visible and governed by the application policy.

The retry predicate permits another attempt only when the operation deadline has room for the configured connection-plus-response budget and selected delay. Exponential backoff is capped, and jitter is applied within that cap. The operation can stop before the maximum attempt count; if a 429 cannot be retried, it is returned with a safe, bounded `Retry-After` header.

## Circuit breaker and bulkhead

The circuit breaker is outside the retry decorator, so an exhausted provider operation is recorded as one failure rather than one failure per attempt. Expected provider results such as 400, 422, and 429 return normally and are not counted as infrastructure failures. Protocol errors and exhausted transport/5xx failures are recorded as failures.

When open, the breaker rejects before contacting the provider. When the bulkhead is full, the request also fails before a provider call. Both cases move a claimed payment back to `CREATED` with an explicit failure code and HTTP 503; neither is reported as success or permanent payment failure.

The semaphore permit remains held for the complete retry sequence, including backoff. This bounds concurrent in-flight operations without consuming a separate worker pool. The Apache connection pool is independently limited to ten total/per-route connections. The bulkhead does not cancel a request already running at the provider.

The half-open permitted-call count is explicitly configured to three. Focused tests cover OPEN rejection and the three successful HALF_OPEN probes required to return to CLOSED.

## Outcome mapping

| Provider result | Local result |
|---|---|
| Valid 2xx success with matching transaction reference | `SUCCESS` |
| Valid 422 business decline | `FAILED`, HTTP 422 |
| Provider 400/401/403 | `FAILED`, HTTP 502 |
| Provider 429 | `CREATED`, HTTP 429; forward `Retry-After` only if safe and bounded |
| Exhausted transport or 5xx attempt | `UNKNOWN`, HTTP 202 |
| Circuit open or bulkhead full before submission | `CREATED`, HTTP 503 |

The service does not claim that a timeout cancels provider-side processing. Ambiguous results are recorded as `UNKNOWN` and receive a durable reconciliation task. The worker also recovers `PROCESSING` rows older than the provider operation timeout plus the reconciliation lease duration, which covers process restarts or database failures after provider I/O. It claims due rows using `FOR UPDATE SKIP LOCKED`, performs provider lookup outside transactions, and resolves only an exact transaction-reference match. 404, transport, 5xx, and malformed results are retried with bounded exponential jitter; a 429 can supply a bounded `Retry-After`. When the persistent attempt limit is exhausted, the payment stays `UNKNOWN` and its work row is marked `MANUAL`.

The worker's claim lease expires so another instance can recover work after a crash. Each claim receives a new token; results from an older worker are discarded if another instance has reclaimed the lease.

## Metrics and logging

Metrics use bounded labels (`outcome`, payment `status`, and breaker `state`). No payment, order, idempotency, or correlation identifiers are metric tags. Provider retries and reconciliation attempts/durations are counted with bounded outcomes. Retry logs contain attempt number and exception class only; secrets, Authorization values, and full payment payloads are not logged.
