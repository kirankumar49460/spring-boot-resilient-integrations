# Spring Boot Resilient Integrations

Reference implementation for demonstrating resilient third-party payment calls with Java 21, Spring Boot, PostgreSQL, and Resilience4j. The payment gateway is a separate mock application; all business identifiers and test data are synthetic.

## What is implemented

- Two Maven applications: `payment-service` and `mock-payment-provider`.
- Durable API/provider idempotency, payload fingerprinting, concurrent-claim protection, and payment state history.
- Persistent reconciliation for `UNKNOWN` payments, including recovery of stale `PROCESSING` payments after a crash, with PostgreSQL work claiming, lease fencing, bounded retries, and manual-investigation status when attempts are exhausted.
- OAuth2 client-credentials for outbound provider calls.
- Local Basic authentication and non-local JWT resource-server security with issuer, timestamps, signature, and audience validation.
- Connection, response, and overall operation deadlines; bounded provider response bodies; bounded exponential-jitter retry, safe deadline-bounded `Retry-After`, circuit breaker with three half-open probes, and semaphore bulkhead.
- Generated OpenAPI and Swagger UI documentation for the payment API.
- Correlation IDs, W3C trace propagation, Micrometer metrics, Prometheus scraping, and structured console logging.
- PostgreSQL migrations, Docker images, Compose, Testcontainers tests, JaCoCo reports, and GitHub Actions CI.

The application is a teaching example, not a payment processor or a production-ready turnkey service; see [Known limitations](#known-limitations).

## Technology

- Java 21, Spring Boot 4.2.1, Maven Wrapper
- Spring MVC and `RestClient`
- Spring Data JPA, PostgreSQL 18, Flyway
- Resilience4j 2.4.0
- Actuator, Micrometer/Prometheus, Spring Boot OpenTelemetry integration
- JUnit 5, Testcontainers 2.0.5, WireMock 3.13.3

## Architecture

```mermaid
flowchart LR
    C[Authenticated client] --> API[Payment REST API]
    API --> IDEM[(PostgreSQL<br/>payments, idempotency, history)]
    API --> RES[Deadline + Retry + Circuit Breaker + Bulkhead]
    RES --> HTTP[RestClient + OAuth2 client credentials]
    HTTP --> MOCK[Mock payment provider]
    MOCK --> DB[(PostgreSQL<br/>provider idempotency)]
    API -->|UNKNOWN payment| WORKER[Persistent reconciliation worker]
    WORKER --> IDEM
    WORKER -->|GET by transaction reference| MOCK
    API --> OBS[Actuator + Micrometer + W3C tracing]
    WORKER --> OBS
```

See [docs/architecture.md](docs/architecture.md) and [docs/architecture-decisions.md](docs/architecture-decisions.md) for the detailed flow, schema, state model, and trade-offs.

## Prerequisites

- Java 21 for local Maven commands.
- Docker Engine with Docker Compose v2 for the complete stack and Testcontainers.
- A shell with `openssl` for generating local-only values in the examples below.

## Start with Docker Compose

The Compose stack starts PostgreSQL, the local mock provider, and the payment service. Flyway initializes both schemas; no manual database setup is needed.

```sh
export POSTGRES_PASSWORD="$(openssl rand -hex 24)"
export MOCK_OAUTH_CLIENT_SECRET="$(openssl rand -hex 24)"
export PAYMENT_LOCAL_API_USERNAME="local-demo"
export PAYMENT_LOCAL_API_PASSWORD="$(openssl rand -hex 24)"

docker compose up --build -d
docker compose ps
```

The application ports are bound to loopback only:

- Payment API: `http://localhost:8080`
- Mock provider and local scenario controls: `http://localhost:8081`
- PostgreSQL: `localhost:5432`

Stop the stack with `docker compose down`. The named PostgreSQL volume is retained. Use `docker compose down -v` only when intentionally discarding the local demo database.

## Make a payment

The local profile uses HTTP Basic authentication. A non-local deployment requires `PAYMENT_JWT_ISSUER_URI`, `PAYMENT_JWT_AUDIENCE`, and the corresponding OAuth scopes; see [docs/security.md](docs/security.md).

```sh
curl --fail-with-body --user "$PAYMENT_LOCAL_API_USERNAME:$PAYMENT_LOCAL_API_PASSWORD" \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: $(uuidgen)" \
  -H "X-Correlation-ID: demo-order-1001" \
  --data '{"orderId":"ORDER-1001","amount":150.00,"currency":"USD"}' \
  http://localhost:8080/api/payments
```

Other payment endpoints:

- `GET /api/payments/{paymentId}` — authenticated payment details.
- `GET /api/payments/{paymentId}/status` — locally recorded state only; it does not submit another provider payment.
- `GET /v3/api-docs` and `/swagger-ui/index.html` — authenticated OpenAPI document and Swagger UI.

Reuse the same idempotency key and payload to replay the stored result. Reusing the key with a different payload returns `409 Conflict`. Payment reads are scoped to the authenticated principal and appear as `404 Not Found` outside that scope.

## Run and test locally

Run all unit and Testcontainers integration tests:

```sh
./mvnw -B verify
```

The integration tests require a working Docker daemon. Coverage reports are generated under each module's `target/site/jacoco/`; see [docs/testing.md](docs/testing.md) for verified results.

For CI-equivalent stages and test evidence, see [docs/testing.md](docs/testing.md).

## Simulate provider behavior

The scenario control exists only when `mock-payment-provider` runs with the `local` profile:

```sh
curl --fail-with-body -X PUT http://localhost:8081/provider/admin/scenario \
  -H "Content-Type: application/json" \
  --data '{"scenario":"TEMPORARY_FAILURE"}'
```

Available values: `SUCCESS`, `SLOW_RESPONSE`, `TEMPORARY_FAILURE`, `PERMANENT_FAILURE`, `CONNECTION_FAILURE`, `SUCCESS_WITH_LOST_RESPONSE`, `RATE_LIMITED`, and `UNAUTHORIZED`. Restore `SUCCESS` when finished. Behavior and current verification evidence are described in [docs/failure-scenarios.md](docs/failure-scenarios.md).

## Observability

- `GET /actuator/health` is public and does not reveal component details.
- `GET /actuator/prometheus` exposes low-cardinality metrics and requires local Basic credentials.
- Provider request counts/latency, timeouts, retries, circuit-breaker state, reconciliation outcomes, and payment status transitions are instrumented.
- `payment.reconciliation.manual.pending` counts UNKNOWN payments awaiting manual investigation; `payment.reconciliation.exhausted` counts newly exhausted reconciliations after commit. See [docs/security.md](docs/security.md#manual-reconciliation-operations) for investigation steps and example alerts.
- Valid `X-Correlation-ID` values are propagated; invalid or missing values are replaced. W3C trace context is propagated on outbound calls.
- Structured logs include the correlation ID in MDC. Authorization values, tokens, credentials, and full payment payloads are not logged.

See [docs/resilience-patterns.md](docs/resilience-patterns.md) and [docs/security.md](docs/security.md).

## Known limitations

- Manual-investigation reconciliation cases remain `UNKNOWN`; this demo does not include an operator-facing queue, replay, or audit workflow for resolving them.
- `Retry-After` is retried only when valid, within the configured maximum, and within the operation deadline; otherwise HTTP 429 is returned without another provider call.
- Non-local JWT validation is tested against a local issuer/JWKS fixture, not a production identity provider.
- The mock provider's `CONNECTION_FAILURE` scenario is a deterministic HTTP 502, not a TCP-level connection fault.
- Example alerts require deployment-specific thresholds and routing; no production dashboard is included.
- This demo does not claim exactly-once distributed execution. The database and provider's durable idempotency keys reduce duplicate effects; they do not make a network transaction atomic.

The complete current scope and outstanding acceptance work are tracked in [docs/article-notes.md](docs/article-notes.md).
