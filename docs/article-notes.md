# Article notes: Designing Resilient Third-Party Integrations with Spring Boot

These notes record implementation details and verified evidence for a future technical article. They do not claim production reliability, performance improvements, or exactly-once execution.

## Problem

A payment provider can be slow, unavailable, reject a request, or complete processing while the caller loses the response. A timeout is therefore not equivalent to a confirmed payment failure. Duplicate client submissions and network retries also need separate idempotency boundaries.

## Architecture

The repository contains:

- `payment-service`: authenticated REST API, local payment persistence, idempotency, state transitions, OAuth-enabled `RestClient`, resilience controls, metrics, and tracing.
- `mock-payment-provider`: separate provider API, local OAuth endpoint and scenario controls, and provider-side PostgreSQL idempotency.
- PostgreSQL schemas `payment_service` and `mock_provider`.

The client uses a caller idempotency key. The payment service scopes and fingerprints it, then sends a stable transaction reference and the same key to the provider. The provider persists its own result. State history is kept locally.

## Design choices

- **RestClient:** synchronous Spring API with explicit Apache HttpClient 5 timeouts and tracing instrumentation.
- **PostgreSQL:** durable unique constraints coordinate idempotency across requests and restarts.
- **Stable UNKNOWN state:** transport ambiguity is not mislabeled as failure or success.
- **Retry boundary:** transport/5xx failures and bounded 429 `Retry-After` responses can be retried; every POST reuses the provider key and must fit the overall deadline.
- **Persistent reconciliation:** ambiguous outcomes create a durable lookup task. Transactional `SKIP LOCKED` claims occur immediately before each provider call, with expiring leases and claim-token fencing; exhausted attempts remain `UNKNOWN` for manual investigation.
- **Bounded provider responses:** creation and lookup bodies have a configurable byte limit enforced while reading, not only from headers.
- **API discoverability:** authenticated OpenAPI JSON and Swagger UI are enabled for the payment service.
- **Circuit breaker + bulkhead:** the breaker avoids repeatedly calling an unhealthy dependency; the semaphore bounds concurrent calls while the breaker is closed.
- **Local vs deployed security:** Basic credentials are explicit in local mode; non-local mode requires JWT signature, issuer, expiration, audience, and read/write scopes, and validates not-before when present.

Trade-offs and incomplete requirements are documented in [architecture-decisions.md](architecture-decisions.md) and [resilience-patterns.md](resilience-patterns.md).

## Failure scenarios

WireMock verifies 503 recovery with the same key, a one-second 429 retry using the same key, over-limit `Retry-After` no-retry, confirmed 422 decline, permanent 400 rejection, and a five-second provider delay resulting in HTTP 202/`UNKNOWN` under a two-second response timeout. Integration tests confirm transaction-reference reconciliation, retry scheduling on provider not-found, expired-lease reclamation, stale-worker fencing, and exhausted-attempt manual status.

The local provider supports eight scenarios. `CONNECTION_FAILURE` is an HTTP 502 simulation, not a socket-level fault. `SUCCESS_WITH_LOST_RESPONSE` persists provider success before closing the response; reconciliation looks up ambiguous outcomes using the existing transaction reference.

## Verified evidence

On the current Java 21 environment:

- `./mvnw -B verify`: 57 tests passed, zero failures/errors/skips.
- Payment core (`application`, `domain`, `integration`, `persistence`) line coverage: 754/841 (89.66%) from JaCoCo after clean verification and subsequent verify runs.
- `docker compose config --quiet` and both image builds succeeded.
- An isolated Compose stack reached healthy status for PostgreSQL, provider, and payment service; an authenticated payment returned HTTP 201 with `SUCCESS`.
- The isolated validation containers, volume, and images were removed afterward.

These are functional test results only; no throughput benchmark or reliability statistic was measured.

## Observability findings

Prometheus exposes bounded provider request outcome and duration metrics, timeout and retry counts, breaker state gauges, reconciliation attempt/duration metrics, and payment status transition counters. W3C trace context and validated correlation IDs propagate to synchronous provider calls. Structured logs avoid credentials, tokens, and full payment data.

The manual-investigation backlog is a database-backed gauge; committed exhaustion events increment a per-process counter and emit a structured warning. Example alert rules and the operator investigation procedure are in [security.md](security.md#manual-reconciliation-operations). No production dashboard is included.

## Remaining work and limitations

- Add OAuth token retrieval failure coverage and API-level circuit/bulkhead admission mapping.
- Validate the JWT configuration against the intended production identity provider and deployment.
- Add operator-facing inspection/replay workflows for reconciliation rows marked for manual investigation.
- Review production issuer/JWKS, TLS termination, key rotation, deployment secret management, and operational limits for a real deployment.

## Public references

- [Spring Boot reference documentation](https://docs.spring.io/spring-boot/reference/)
- [Spring Security OAuth2 Resource Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/)
- [Spring Security OAuth2 Client](https://docs.spring.io/spring-security/reference/servlet/oauth2/client/)
- [Spring Framework `RestClient`](https://docs.spring.io/spring-framework/reference/integration/rest-clients.html#rest-restclient)
- [Resilience4j documentation](https://resilience4j.readme.io/)
- [PostgreSQL documentation](https://www.postgresql.org/docs/)
- [Micrometer documentation](https://docs.micrometer.io/)
- [OpenTelemetry documentation](https://opentelemetry.io/docs/)
- [Testcontainers for Java](https://java.testcontainers.org/)
- [WireMock documentation](https://wiremock.org/docs/)
