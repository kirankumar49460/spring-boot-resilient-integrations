# Testing

## Run the full suite

Requirements: Java 21 and Docker available to Testcontainers.

```sh
./mvnw -B verify
```

The build runs JUnit 5 unit and integration tests and generates JaCoCo HTML/XML reports under each module's `target/site/jacoco/`.

For CI-equivalent separated stages:

```sh
./mvnw -B -DskipTests package
./mvnw -B -Dtest=PaymentStateMachineTests,ProviderCallResilienceTests \
  -Dsurefire.failIfNoSpecifiedTests=false test
./mvnw -B -Dtest=PaymentApiIntegrationTests,PaymentRecoveryRestartIntegrationTests,JwtAuthenticationIntegrationTests,ProviderPaymentIntegrationTests \
  -Dsurefire.failIfNoSpecifiedTests=false test
./mvnw -B jacoco:report
```

## Current verified evidence

Latest full verification:

- Payment service: 46 tests, 0 failures/errors/skips.
- Mock provider: 11 tests, 0 failures/errors/skips.
- Total: 57 tests.
- Payment core line coverage (`application`, `domain`, `integration`, and `persistence`): 754/841 lines, 89.66%.
- Payment service overall line coverage: 861/951 lines, 90.54%; mock provider: 167/189 lines, 88.36%.
- Compose startup: PostgreSQL, provider, and payment service all reached healthy; an authenticated payment request returned HTTP 201 with provider success.

Coverage is reported but the 85% core target is not currently enforced as a Maven build failure rule. These results follow a clean verification and a subsequent `verify`; JaCoCo appends execution data between runs.

## Test responsibilities

- `PaymentStateMachineTests`: valid and invalid local state transitions.
- `ProviderCallResilienceTests`: exponential-jitter bounds, delta/date `Retry-After` parsing, deadline-bounded retries, open-circuit rejection, three-probe half-open recovery, and no-wait bulkhead saturation.
- `PaymentApiIntegrationTests`: API validation, idempotency replay/conflict/concurrency, authentication, scoped reads, correlation/tracing, provider outcome mapping, fixed-length and chunked response limits, malformed responses, timeout-to-UNKNOWN, retry behavior, OpenAPI authentication, reconciliation success/retry, slow concurrent workers, lease expiry/reclaim and fencing, exhaustion, and metrics.
- `JwtAuthenticationIntegrationTests`: signed tokens against a local issuer/JWKS fixture, including wrong signatures, issuer, expiration, not-before, audience, and authorization scope.
- `PaymentRecoveryRestartIntegrationTests`: real Spring application-context shutdown/restart against the same PostgreSQL Testcontainer, stale `PROCESSING` recovery and provider reconciliation after restart, concurrent recovery workers, and rollback/retry after a PostgreSQL constraint failure.
- `ProviderPaymentIntegrationTests`: provider idempotency, merchant-scoped lookup, scenario behavior, persistence, and OAuth token endpoint behavior.

The end-to-end suite uses Testcontainers PostgreSQL and WireMock. It does not depend on external payment services. WireMock's controlled delay is used to test the response timeout; no arbitrary test sleep is used for synchronization.

## Remaining test gaps

- Scheduled timing is tested through direct deterministic worker invocation rather than wall-clock scheduler waits.
- Stale recovery is exercised after an application-context restart against persistent PostgreSQL data, and recovery concurrency plus transaction rollback/retry are covered with PostgreSQL Testcontainers. This does not simulate a network partition or database process outage.
- JWT tests use a local issuer/JWKS fixture rather than a production identity provider; API-level circuit/bulkhead admission mapping needs additional evidence.
- A true TCP-level provider disconnect is not covered by the mock provider's `CONNECTION_FAILURE` scenario.
