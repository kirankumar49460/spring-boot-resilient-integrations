# Architecture decisions

## ADR-001: Use Spring `RestClient` for synchronous provider calls

**Status:** Accepted for the reference application.

**Context:** The demo needs a clear request/response path that supports Spring observation/tracing, OAuth client-credentials integration, explicit connection/response timeouts, and a controlled HTTP request factory.

**Decision:** Use Spring `RestClient` backed by Apache HttpClient 5. Disable Apache's automatic retries; all retries must pass through the explicit Resilience4j policy.

**Consequences:** The flow is simple to follow and the caller can return an immediate result. It occupies a request thread while waiting, so it is not a high-throughput asynchronous architecture.

## ADR-002: Keep payment submission synchronous in this demo

**Status:** Accepted for the reference application.

**Context:** A synchronous API makes the resilience behavior observable with one request and one response.

**Decision:** Attempt the provider call within a five-second operation budget and return a payment state/result directly.

**Consequences:** A slow dependency consumes a servlet thread and a bulkhead permit. A timeout does not cancel work already performed by the provider. A production asynchronous design could accept a command, persist an outbox item, and report a processing resource, but that is outside the current implementation.

## ADR-003: Use PostgreSQL for idempotency and payment state

**Status:** Accepted.

**Context:** An in-memory cache cannot survive restarts or arbitrate concurrent requests across instances.

**Decision:** Store client-scoped operation keys, request fingerprints, payment outcomes, and state history in PostgreSQL with unique constraints and short transactions.

**Consequences:** The API can replay a matching request and reject a changed payload. Provider-level idempotency is implemented independently. This reduces duplicate side effects but does not provide exactly-once distributed execution.

## ADR-004: Retry only with stable provider idempotency

**Status:** Accepted, with incomplete policy requirements noted.

**Context:** A payment POST can succeed remotely while its response is lost.

**Decision:** Retries reuse the original key, and the mock provider stores its result durably. Retry transport failures and 5xx responses only when the operation deadline allows another attempt.

**Consequences:** This demo currently uses a fixed retry delay and does not automatically retry 429. Exponential backoff, jitter, and deadline-bounded `Retry-After` retry remain outstanding. If the real provider does not guarantee durable idempotency for the supplied key, ambiguous payment requests must not be retried automatically.

## ADR-005: Preserve ambiguous results as `UNKNOWN`

**Status:** Accepted.

**Context:** A connection/read timeout does not prove that the provider failed to process a request.

**Decision:** Persist `UNKNOWN` after an ambiguous provider outcome instead of reporting `FAILED` or returning a fake success.

**Consequences:** A safe reconciliation workflow is required to resolve the state. The provider status lookup and reconciliation table exist, but a database-backed worker/scheduler is still missing.

## ADR-006: Use circuit breaker and bulkhead together

**Status:** Accepted.

**Context:** A breaker limits repeated calls to a failing provider; a breaker alone does not bound concurrent calls while it is closed or half-open.

**Decision:** Use a circuit breaker around the complete retry sequence and a no-wait semaphore bulkhead around the operation.

**Consequences:** The bulkhead bounds concurrent provider operations to ten while the HTTP connection pool is independently limited to ten connections. Half-open recovery uses the current library default rather than an explicitly configured three probes; that remains a follow-up.

## ADR-007: Separate local and non-local inbound security

**Status:** Accepted.

**Context:** Developers need a self-contained demo identity, while deployed API endpoints require real authentication.

**Decision:** `local` uses explicit, environment-supplied Basic credentials. Non-local profiles require JWT validation and read/write scopes.

**Consequences:** The default profile is not an anonymous production fallback. The local scenario controls and token endpoint must not be exposed outside loopback development.
