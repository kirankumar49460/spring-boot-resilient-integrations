# Architecture

## Components and request flow

```mermaid
sequenceDiagram
    participant Client
    participant API as Payment API
    participant DB as PostgreSQL
    participant Res as Resilience policies
    participant OAuth as Local/External OAuth server
    participant Provider as Mock payment provider

    Client->>API: POST /api/payments + Idempotency-Key
    API->>API: Authenticate, validate, resolve correlation ID
    API->>DB: Find or create scoped idempotency record and payment
    API->>OAuth: Client-credentials token request (cached by Spring Security)
    API->>DB: Claim CREATED -> PROCESSING
    API->>Res: Submit with operation deadline
    Res->>Provider: POST /provider/payments with same idempotency key
    Provider->>DB: Persist provider result / resolve duplicate
    Provider-->>Res: Result, rejection, rate limit, or server error
    Res-->>API: Result or bounded failure
    API->>DB: Persist final/uncertain state and history
    API-->>Client: Status, payment, and X-Correlation-ID
    opt Payment outcome is UNKNOWN or the service restarts with a stale PROCESSING payment
        API->>DB: Persist reconciliation work
        Worker->>DB: Claim due work with SKIP LOCKED and a lease
        Worker->>OAuth: Reuse client-credentials token
        Worker->>Provider: GET by merchant and transaction reference
        Provider-->>Worker: Confirmed result or not found
        Worker->>DB: Resolve payment or schedule bounded retry
    end
```

Provider HTTP calls run outside the short database transactions used to create, claim, or update state. The API uses a stable merchant-generated transaction reference so the reconciliation worker can query the provider without creating another payment.

## Modules

### `payment-service`

Layered packages:

- `controller`: payment endpoints and ProblemDetail validation/conflict responses.
- `application`: idempotency, orchestration, deadline, provider outcome mapping.
- `domain`: status enum and transition rules.
- `persistence`: JPA repositories/entities and short transactional state writers.
- `integration`: OAuth-enabled `RestClient` adapter and Resilience4j policies.
- `security`: profile-specific inbound security.
- `observability`: correlation filter/resolver and MDC integration.

### `mock-payment-provider`

Standalone Spring Boot application with durable provider-side idempotency, status lookup, a local-only OAuth token endpoint, and local-only scenario administration. The provider has its own schema in the shared PostgreSQL instance; the payment application does not depend on the provider module's Java classes.

## Data model

Both modules use Flyway-managed PostgreSQL schemas.

`payment_service` contains:

- `payments`: stable payment and transaction references, amount/currency, status, provider transaction ID, failure code, UTC timestamps, optimistic version.
- `idempotency_records`: client scope, operation, key, fingerprint, and payment FK. A unique constraint enforces `(client_scope, operation, idempotency_key)`.
- `payment_state_history`: append-only state transition reason and timestamp.
- `reconciliation_attempts`: durable attempt schedule, outcome, lease expiry, and claim token. Each `UNKNOWN` payment gets a pending row. Stale `PROCESSING` payments are recovered to `UNKNOWN` and scheduled for lookup; due work is claimed transactionally and provider lookups run outside database transactions.

`mock_provider.provider_payments` uniquely constrains `(merchant_id, idempotency_key)` and `transaction_reference`. It records provider-side result and request fingerprint.

The payment API scope is the authenticated principal name. Payment reads enforce the same scope and return 404 for a different client. The service stores no card number or payment credentials.

## State model

```mermaid
stateDiagram-v2
    [*] --> CREATED
    CREATED --> PROCESSING
    PROCESSING --> SUCCESS
    PROCESSING --> FAILED
    PROCESSING --> UNKNOWN: stale after operation timeout plus lease grace
    PROCESSING --> CREATED: known not submitted / rate limited / local admission rejection
    UNKNOWN --> SUCCESS: future reconciliation
    UNKNOWN --> FAILED: future reconciliation
```

The reconciliation worker first claims stale `PROCESSING` rows with `SKIP LOCKED`, using a threshold of the provider operation timeout plus the reconciliation lease duration. It atomically transitions each stale payment to `UNKNOWN`, records history, and creates durable lookup work. This lets a restarted service reconcile outcomes lost between provider I/O and local persistence. The worker resolves only a provider response that matches the stored transaction reference. A confirmed provider success/failure transitions `UNKNOWN` to the corresponding terminal state. Provider not-found, transient failures, and malformed responses use bounded exponential-jitter retries; exhausted attempts remain `UNKNOWN` and are marked for manual investigation.

Claiming uses PostgreSQL `FOR UPDATE SKIP LOCKED`, a lease expiry, and a per-claim token. This lets another service instance reclaim work after a crash while preventing an older, slow worker from overwriting the newer claim's result. Provider I/O is outside the short database transactions used to claim and complete work.

## Runtime topology

`compose.yaml` starts PostgreSQL, the mock provider, and payment service. Both application containers wait for PostgreSQL; the payment service also waits for a healthy provider. Images use a Java 21 build stage and a smaller Java 21 runtime stage, run as UID 10001, and expose health checks. Published ports are bound to loopback.

The Compose stack explicitly activates the `local` profile. A non-local payment-service process requires `PAYMENT_JWT_ISSUER_URI` and uses JWT authentication.
