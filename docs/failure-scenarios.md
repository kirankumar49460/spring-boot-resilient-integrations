# Failure scenarios

Run the mock provider with the `local` profile. Its scenario endpoint is local-only:

```sh
curl --fail-with-body -X PUT http://localhost:8081/provider/admin/scenario \
  -H "Content-Type: application/json" \
  --data '{"scenario":"SLOW_RESPONSE"}'
```

Restore the default after a scenario:

```sh
curl --fail-with-body -X PUT http://localhost:8081/provider/admin/scenario \
  -H "Content-Type: application/json" \
  --data '{"scenario":"SUCCESS"}'
```

## Available scenarios and current behavior

| Scenario | Provider behavior | Expected payment-service result | Evidence/status |
|---|---|---|---|
| `SUCCESS` | Persist and return success | `SUCCESS`, HTTP 201; matching replay returns stored result | Verified by payment and provider integration tests and Compose smoke test |
| `SLOW_RESPONSE` | Persist, then delay response (default 5s) | Client response timeout is 2s; result becomes `UNKNOWN`, HTTP 202 | Delay/UNKNOWN/timeout metric verified with WireMock |
| `TEMPORARY_FAILURE` | Return HTTP 503 before persisting | Bounded retries with the same idempotency key; exhausted result is uncertain | Retry-and-recover behavior verified with WireMock; provider scenario is useful for repeated failure |
| `PERMANENT_FAILURE` | Persist a confirmed declined result and return HTTP 422 | `FAILED`, HTTP 422 | Decline mapping verified with WireMock |
| `CONNECTION_FAILURE` | Return deterministic HTTP 502 | Retried as a server error, then `UNKNOWN` if exhausted | Not a real socket-level connection failure |
| `SUCCESS_WITH_LOST_RESPONSE` | Persist success, then close the connection without a complete response | The stable idempotency key may recover on a repeated POST; otherwise `UNKNOWN` is reconciled by transaction reference | Provider replay and durable reconciliation are covered by integration tests |
| `RATE_LIMITED` | Return HTTP 429 with `Retry-After` | Retry only when the header is valid, within the configured maximum, and fits the operation deadline; otherwise return 429 and keep payment `CREATED` | Delay, same-key retry, and over-limit no-retry behavior are verified |
| `UNAUTHORIZED` | Return HTTP 401 before persisting | Provider error maps to `FAILED`, HTTP 502 | Scenario exists |

Failure simulations are deterministic for the selected global scenario, but switching it affects all concurrent demo requests. Do not expose `/provider/admin/scenario` outside a local demonstration.

## Automated evidence

WireMock tests verify:

- A transient 503 can recover on the next attempt and both requests carry the same idempotency key.
- 400 and 422 are not retried. A valid 429 `Retry-After` is respected when it fits the configured maximum and operation deadline.
- A delayed provider response is recorded as `UNKNOWN`, not as confirmed success or failure.
- Open/half-open circuit behavior, retry jitter/deadline limits, and saturated-bulkhead rejection are covered by focused resilience tests.
- An ambiguous payment can be resolved by a transaction-reference lookup; provider not-found schedules another durable attempt.
- Expired reconciliation leases can be reclaimed, stale workers are fenced by claim tokens, and exhausted work remains `UNKNOWN` for manual investigation.

See [testing.md](testing.md) for the current full suite and the cases not yet covered.
