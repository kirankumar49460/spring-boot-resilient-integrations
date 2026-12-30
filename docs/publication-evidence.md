# Publication evidence: resilient third-party integrations

Evidence notes for **“Designing Resilient Third-Party Integrations with Spring Boot: Beyond Retries and Circuit Breakers.”** This is a source-grounded reference for article preparation, not the article itself.

## Evidence conventions

- **Implemented** means the behavior exists in the current Java/configuration source.
- **Tested** means a named automated test exercises the behavior. A passing test is evidence for that tested case, not a production guarantee.
- **Documented only** means the source documents an intention, advice, or limitation but the behavior is not established by implementation/tests cited here.
- All names, data, and scenarios described are generic demo material. The sample is not production-certified and does not claim exactly-once payment processing.

### Source map

These are the primary source and test files behind the claims below. Individual test method names are given with each topic.

- Application/API: [PaymentController](../payment-service/src/main/java/com/example/resilience/payment/controller/PaymentController.java), [PaymentApplicationService](../payment-service/src/main/java/com/example/resilience/payment/application/PaymentApplicationService.java), [PaymentExecutionService](../payment-service/src/main/java/com/example/resilience/payment/application/PaymentExecutionService.java), [PaymentStatus / PaymentStateMachine](../payment-service/src/main/java/com/example/resilience/payment/domain/PaymentStateMachine.java).
- Provider integration: [ProviderCallResilience](../payment-service/src/main/java/com/example/resilience/payment/integration/ProviderCallResilience.java), [RetryAfterPolicy](../payment-service/src/main/java/com/example/resilience/payment/integration/RetryAfterPolicy.java), [ExponentialBackoffPolicy](../payment-service/src/main/java/com/example/resilience/payment/integration/ExponentialBackoffPolicy.java), [ProviderPaymentClient](../payment-service/src/main/java/com/example/resilience/payment/integration/ProviderPaymentClient.java), [ProviderClientConfiguration](../payment-service/src/main/java/com/example/resilience/payment/integration/ProviderClientConfiguration.java), [PaymentOperationDeadline](../payment-service/src/main/java/com/example/resilience/payment/application/PaymentOperationDeadline.java).
- Persistence and recovery: [PaymentPersistenceWriter](../payment-service/src/main/java/com/example/resilience/payment/persistence/PaymentPersistenceWriter.java), [ReconciliationPersistenceWriter](../payment-service/src/main/java/com/example/resilience/payment/persistence/ReconciliationPersistenceWriter.java), [ReconciliationAttemptRepository](../payment-service/src/main/java/com/example/resilience/payment/persistence/ReconciliationAttemptRepository.java), [PaymentRepository](../payment-service/src/main/java/com/example/resilience/payment/persistence/PaymentRepository.java), [PaymentReconciliationService](../payment-service/src/main/java/com/example/resilience/payment/application/PaymentReconciliationService.java), [ProviderPaymentService](../mock-payment-provider/src/main/java/com/example/resilience/provider/application/ProviderPaymentService.java).
- Security and observability: [SecurityConfiguration](../payment-service/src/main/java/com/example/resilience/payment/config/SecurityConfiguration.java), [CorrelationIdFilter](../payment-service/src/main/java/com/example/resilience/payment/observability/CorrelationIdFilter.java), [CorrelationIdResolver](../payment-service/src/main/java/com/example/resilience/payment/observability/CorrelationIdResolver.java).
- Primary test suites: [PaymentApiIntegrationTests](../payment-service/src/test/java/com/example/resilience/payment/PaymentApiIntegrationTests.java), [PaymentRecoveryRestartIntegrationTests](../payment-service/src/test/java/com/example/resilience/payment/PaymentRecoveryRestartIntegrationTests.java), [PaymentStateMachineTests](../payment-service/src/test/java/com/example/resilience/payment/PaymentStateMachineTests.java), [ProviderCallResilienceTests](../payment-service/src/test/java/com/example/resilience/payment/integration/ProviderCallResilienceTests.java), [JwtAuthenticationIntegrationTests](../payment-service/src/test/java/com/example/resilience/payment/JwtAuthenticationIntegrationTests.java), [ProviderPaymentIntegrationTests](../mock-payment-provider/src/test/java/com/example/resilience/provider/ProviderPaymentIntegrationTests.java).

## 1. Architecture overview

The repository is a Java 21 / Spring Boot multi-module reference application with two independently runnable Spring applications:

1. `payment-service` exposes the payment REST API, authenticates callers, persists local payment/idempotency/state-history data, calls a provider through Spring `RestClient`, and runs persistent reconciliation.
2. `mock-payment-provider` exposes provider-style create and lookup endpoints and persists its own idempotency and payment result data.
3. PostgreSQL hosts separate `payment_service` and `mock_provider` schemas. Flyway manages schemas; the two applications communicate over HTTP rather than importing one another's Java classes.

On `POST /api/payments`, the service validates/authenticates the request, scopes the caller idempotency key to the authenticated principal, creates or replays the local payment, obtains a client-credentials token, claims `CREATED -> PROCESSING`, invokes the provider under resilience controls, and persists the resulting state and history. Provider I/O is outside the short database transactions used to create, claim, or update state. A `PROCESSING` or `UNKNOWN` outcome is returned as accepted rather than represented as a confirmed payment result.

**Evidence:** [architecture.md](architecture.md), [README.md](../README.md); implementation: `PaymentController`, `PaymentApplicationService`, `PaymentExecutionService`, `ProviderPaymentClient`, `PaymentPersistenceWriter`, `PaymentReconciliationService`, and provider `ProviderPaymentController` / `ProviderPaymentService`. Tests: `PaymentApiIntegrationTests.createsPaymentAndPropagatesCorrelationAndTraceContext`, `PaymentApiIntegrationTests.stateTransitionsAndHistoryAreCommittedTogether`, and provider `matchingIdempotencyKeyReplaysStoredProviderPayment`.

## 2. Implemented resilience patterns

| Pattern | Current implementation | Evidence and test coverage |
|---|---|---|
| Explicit network timeouts and operation budget | Apache HttpClient 5 request factory sets connection, connection-pool acquisition, provider response, and separate OAuth-token response timeouts. The controller creates a monotonic overall operation deadline; retry admission checks whether enough time remains for another attempt and delay. | `ProviderClientConfiguration`, `PaymentOperationDeadline`, `PaymentExecutionService`, `ProviderCallResilience`, `application.properties`; `ProviderCallResilienceTests.stopsRetryingWhenDeadlineCannotFitAnotherAttempt`, `PaymentApiIntegrationTests.delayedProviderResponseProducesUnknownOutcomeAndTimeoutMetric`. |
| Bounded retry | Up to three attempts including the first; transport failures and 5xx are retryable. Exponential backoff has a 100 ms initial delay, 1 s maximum, and 20% jitter by default. Each POST uses the original idempotency key. | `ProviderCallResilience`, `ExponentialBackoffPolicy`, `PaymentExecutionService`; `ProviderCallResilienceTests.retriesServerFailureAndReturnsSuccessfulResponse`, `exponentialBackoffAppliesJitterAndCapsDelay`, `PaymentApiIntegrationTests.retriesTransientProviderServerErrorWithTheSameIdempotencyKey`. |
| Conditional `Retry-After` | A 429 is retried only when its delta-seconds or RFC 1123 HTTP-date value parses, is no more than the configured 2 s maximum, and fits the operation deadline. Otherwise it returns 429 and the payment remains `CREATED`. | `RetryAfterPolicy`, `ProviderCallResilience`, `PaymentExecutionService`, `PaymentController`; `ProviderCallResilienceTests.retriesRateLimitOnlyWhenRetryAfterFitsTheOperationDeadline`, `returnsRateLimitWithoutRetryWhenRetryAfterIsMissingOrExceedsMaximum`, `parsesDeltaAndHttpDateRetryAfterValues`; API tests for retry/no-retry 429. |
| Circuit breaker | A 10-call sliding window, at least 5 calls, 50% failure threshold, and 10 s open duration by default. Three half-open calls are explicitly permitted. Because the breaker wraps the retry sequence, exhausted failures are counted as one failed operation. | `ProviderCallResilience`, `application.properties`; `ProviderCallResilienceTests.openCircuitRejectsCallBeforeContactingProvider`, `halfOpenCircuitClosesAfterThreeSuccessfulProbeCalls`. |
| Semaphore bulkhead and connection pool | No-wait semaphore bulkhead defaults to 10 concurrent provider operations; the HTTP connection pool is independently set to 10 total and per route. A saturated bulkhead rejects before provider I/O. | `ProviderCallResilience`, `ProviderClientConfiguration`, `PaymentExecutionService`; `ProviderCallResilienceTests.bulkheadRejectsConcurrentCallWithoutWaiting`. |
| Durable idempotency | Local key records are unique by client scope, operation, and key and store a request fingerprint. A matching request replays the payment; changed content conflicts. Provider persistence independently scopes a key by merchant and verifies its fingerprint. | `PaymentApplicationService`, `PaymentRequestFingerprinter`, `IdempotencyRecordEntity`, `ProviderPaymentService`, provider persistence/migrations; `PaymentApiIntegrationTests.matchingKeyReturnsExistingPaymentAndCanonicalAmount`, `reusingKeyWithDifferentRequestReturnsConflict`, `concurrentRequestsWithSameKeyCreateOnePayment`; provider replay/conflict/concurrency tests. |
| Bounded provider bodies | Payment create and lookup bodies are read at most configured limit + 1 bytes (65,536 bytes by default), rather than relying only on `Content-Length`. Oversize or malformed create responses are treated as ambiguous; lookup responses are retried or exhausted under reconciliation policy. OAuth token bodies are not covered by this limit. | `ProviderPaymentClient`, `application.properties`, [security.md](security.md); `PaymentApiIntegrationTests.oversizedChunkedCreateResponseRemainsUnknownWithoutAnotherSubmission`, `oversizedFixedLengthAndMalformedCreateResponsesRemainUnknown`, `oversizedAndMalformedReconciliationResponsesScheduleRetries`. |

Apache automatic retries are disabled so the application policy owns retry decisions (`ProviderClientConfiguration`). The bulkhead permit encloses the retry sequence, including backoff. It limits concurrency; it does not cancel a request already running at the provider.

## 3. Important architecture decisions

- **Synchronous `RestClient` flow:** chosen for a compact request/response example and Spring integration. It occupies a request thread while waiting; an asynchronous command/outbox architecture is explicitly out of scope. See ADR-001/002 and `ProviderClientConfiguration`.
- **PostgreSQL durability and uniqueness:** used instead of in-memory coordination so records survive restart and unique constraints arbitrate concurrent requests. Local and provider idempotency are separate boundaries; they do not form an atomic distributed transaction. See ADR-003 and the persistence entities/repositories.
- **Stable `UNKNOWN` for ambiguous outcomes:** a timeout or broken response cannot prove provider failure. The system persists uncertainty and attempts lookup instead of turning it into false success/failure. See ADR-005, `PaymentExecutionService`, `PaymentReconciliationService`.
- **Retry only with a stable provider key:** retries reuse the original key, but this depends on the real provider's durable idempotency semantics. See ADR-004 and `ProviderPaymentService`.
- **Circuit breaker plus bulkhead:** breaker protects against repeated provider failures; bulkhead bounds concurrency while the breaker is closed. See ADR-006 and `ProviderCallResilience`.
- **Profile-specific inbound security:** local Basic authentication supports local use; non-local profiles use JWT resource-server validation and scopes. See ADR-007 and `SecurityConfiguration`.

**Documentation discrepancy:** ADR-004, ADR-005, and ADR-006 contain stale follow-up text that conflicts with the current implementation and newer docs. ADR-004 says fixed delay/no automatic 429 retry, while current code implements jittered exponential backoff and eligible bounded 429 retries. ADR-005 says the reconciliation worker is missing, while the current scheduled, database-backed worker is implemented. ADR-006 says the half-open count uses a library default, while the constructor explicitly configures three probes. The article should cite current source and tests, not those stale statements. The ADR decision/context sections remain useful as historical rationale; their status notes need a separate documentation update.

## 4. Representative code examples

These are short source excerpts (not pseudo-code); see the cited files for full context.

**Only permit explicit state transitions** — `PaymentStateMachine`:

```java
transitions.put(PaymentStatus.CREATED, EnumSet.of(PaymentStatus.PROCESSING));
transitions.put(PaymentStatus.PROCESSING,
        EnumSet.of(PaymentStatus.CREATED, PaymentStatus.SUCCESS, PaymentStatus.FAILED, PaymentStatus.UNKNOWN));
transitions.put(PaymentStatus.UNKNOWN, EnumSet.of(PaymentStatus.SUCCESS, PaymentStatus.FAILED));
```

`PaymentStateMachineTests.permitsDocumentedPaymentTransitions` and `rejectsUndocumentedPaymentTransitions` exercise this state model.

**Claim due reconciliation work without competing workers taking the same rows** — `ReconciliationAttemptRepository`:

```sql
WHERE (status = 'PENDING' AND scheduled_at <= :now)
   OR (status = 'IN_PROGRESS' AND lease_expires_at <= :now)
ORDER BY scheduled_at, id
LIMIT :batchSize
FOR UPDATE SKIP LOCKED
```

The query is part of a transactional writer operation; lease tokens are assigned before provider I/O. See `PaymentApiIntegrationTests.expiredReconciliationLeaseCanBeReclaimedAndFencesTheOldWorker` and `PaymentRecoveryRestartIntegrationTests.concurrentRecoveryWorkersCreateOnlyOneTransitionAndAttempt`.

**Bound a response while reading** — `ProviderPaymentClient`:

```java
byte[] bytes = body.readNBytes(maximumResponseBytes + 1);
if (bytes.length > maximumResponseBytes) {
    throw new ProviderProtocolException("Provider response exceeds configured size limit");
}
```

Evidence: the three oversized/malformed response tests listed in section 2.

## 5. Payment state transitions

The implemented local state graph is:

```text
new -> CREATED -> PROCESSING -> SUCCESS
                           \-> FAILED
                           \-> UNKNOWN -> SUCCESS
                                      \-> FAILED
PROCESSING -> CREATED   (known not submitted / 429 / local admission rejection)
```

`SUCCESS` and `FAILED` have no outgoing transitions in `PaymentStateMachine`. `UNKNOWN` can resolve only to `SUCCESS` or `FAILED`. A provider 2xx is accepted as success only when the response has success status, a matching transaction reference, and a nonblank provider transaction ID. A valid provider 422 decline becomes `FAILED`; rate limit and pre-submission/admission failures return to or remain `CREATED`; ambiguous transport/protocol/exhausted server outcomes become `UNKNOWN`.

The `PaymentEntity` is optimistic-versioned. Persistence writers record state-history rows alongside state changes in the same transaction. The state-transition test verifies committed history. `PaymentStateMachineTests` tests legal and illegal transitions; API tests cover outcomes and history. Sources: `PaymentStatus`, `PaymentStateMachine`, `PaymentEntity`, `PaymentExecutionService`, `PaymentPersistenceWriter`.

## 6. `UNKNOWN` payment recovery design

When a provider call is ambiguous, `PaymentExecutionService` transitions to `UNKNOWN`; `PaymentPersistenceWriter.transition` inserts the first durable reconciliation attempt. The scheduled worker (`PaymentReconciliationService`) claims due work and queries the provider by the pre-existing transaction reference. A lookup is read-only: it does not submit a second payment. The worker accepts only a structurally valid response whose transaction reference exactly matches the local record; confirmed provider status resolves the payment and writes history.

If lookup returns not found, 429, 5xx, a transient transport/protocol error, or an invalid result, it schedules a bounded follow-up attempt with exponential jitter (and a valid, bounded `Retry-After` when supplied). Defaults include eight durable attempts, 1 s polling, 10 s lease, and up to 30 s retry delay. When the attempt budget is exhausted, the attempt becomes `MANUAL`, while the payment remains `UNKNOWN`.

Crash recovery also scans stale `PROCESSING` records older than the provider operation timeout plus lease grace, transitions them to `UNKNOWN`, records history, and creates lookup work. This covers a process restart after provider I/O but before local completion; it does not prove what the provider did.

**Evidence:** `PaymentExecutionService`, `PaymentPersistenceWriter`, `PaymentReconciliationService`, `ReconciliationPersistenceWriter`, `PaymentRepository`, `ReconciliationAttemptRepository`, `ReconciliationAttemptEntity`; `PaymentApiIntegrationTests.reconcilesUnknownPaymentAfterProviderResponseWasLost`, `schedulesAnotherReconciliationAttemptWhenProviderHasNoRecordYet`, `exhaustedReconciliationAttemptsRemainUnknownForManualInvestigation`, `PaymentRecoveryRestartIntegrationTests.restartedApplicationRecoversAndReconcilesPaymentFromPostgres`.

## 7. Reconciliation concurrency handling

Due `PENDING` work and expired `IN_PROGRESS` leases are selected using PostgreSQL `FOR UPDATE SKIP LOCKED` inside a transaction. The writer sets a lease expiry and fresh claim token, then returns a work item; provider HTTP I/O happens outside that claim transaction. A reclaimed lease increments the attempt number. Completion/retry/manual operations lock the row and require the same claim token and an unexpired lease. A stale worker therefore cannot overwrite a result after a newer claim. Stale `PROCESSING` payment recovery uses its own `FOR UPDATE SKIP LOCKED` query; its transition/history/work insertion is transactional.

**Evidence:** `ReconciliationAttemptRepository.lockDueAttempts`, `PaymentRepository.lockStaleProcessingPayments`, `ReconciliationPersistenceWriter.claimDueAttempts`, `findClaimedAttempt`, and `recordResolution`; `PaymentApiIntegrationTests.expiredReconciliationLeaseCanBeReclaimedAndFencesTheOldWorker`, `expiredLeaseCannotCompleteEvenBeforeReclaim`, `concurrentWorkersReclaimSlowProviderCallWithoutStaleOverwrite`, `slowLookupDoesNotLeaseUnstartedWorkAndAnotherWorkerCanClaimIt`; restart/concurrency/rollback tests in `PaymentRecoveryRestartIntegrationTests`.

## 8. Security implementation

- Local profile uses stateless HTTP Basic and requires configured username/password; there is no committed password fallback in the active configuration path.
- Non-local profile uses Spring Security OAuth2 Resource Server JWT validation: issuer discovery/JWKS signature validation, issuer and timestamps, required expiry, configured audience, and `payments.write` for create / `payments.read` for reads. The default timestamp validator checks `nbf` when present.
- The authenticated principal name is the client scope for idempotency and payment reads. A payment ID alone does not grant another principal access; the lookup is constrained and returns not-found outside scope.
- Outbound provider calls use OAuth2 client credentials. Token retrieval is configured separately with a timeout and Spring's authorized-client manager/service.
- Provider response sizes are bounded as described above; normal TLS certificate verification is not disabled in the HTTP client configuration. Local Compose HTTP is a demo boundary, not a production transport.
- Payment request/response model contains order/payment identifiers, amount, currency, status, and provider reference; it does not carry card number or payment credentials. Logs do not include Authorization values, tokens, credentials, or full payment payloads. Correlation IDs are restricted to a bounded character set before response/MDC use.
- Only health is unauthenticated and health details are hidden. The mock provider's local scenario controls and token fixture are local-profile demo features; do not expose them as public deployment endpoints.

**Evidence:** `SecurityConfiguration`, `ProviderClientConfiguration`, `ProviderPaymentClient`, `CorrelationIdResolver`, request/response DTOs, `application.properties`, [security.md](security.md), [README.md](../README.md). Tests: `JwtAuthenticationIntegrationTests.acceptsValidSignedTokenAndEnforcesScope`, `rejectsWrongOrMissingAudienceAndInvalidSignature`, `rejectsWrongIssuerExpiredNotYetValidAndMissingExpiry`; `PaymentApiIntegrationTests.paymentApiRejectsUnauthenticatedRequests`, `paymentLookupIsScopedToAuthenticatedClient`, and provider merchant-scope tests.

## 9. Observability implementation

`CorrelationIdFilter` resolves or generates `X-Correlation-ID`, returns it on the response, places it in MDC for the request, and removes it in `finally`. The Spring tracing configuration uses W3C propagation; outbound provider calls carry the correlation header and trace context. Micrometer/Actuator exposes provider request count/duration and timeout/retry counters, breaker state gauges, payment transition counters, and reconciliation attempt/duration measures. Metric dimensions are bounded outcomes/status/state, not payment, order, idempotency, or correlation identifiers. The pending-manual-reconciliation gauge reads current database state; the exhaustion counter is per process and is not durable.

Structured warning logs for manual investigation are registered after commit and include internal payment/attempt UUIDs, attempt number, reason, and error code—not request payload or credentials. The example alert rules and manual-investigation procedure are documentation, not a shipped production dashboard or operator workflow.

**Evidence:** `CorrelationIdFilter`, `CorrelationIdResolver`, `ProviderPaymentClient`, `PaymentPersistenceWriter`, `ReconciliationPersistenceWriter`, `PaymentReconciliationService`, `application.properties`, [security.md](security.md). Tests: `PaymentApiIntegrationTests.createsPaymentAndPropagatesCorrelationAndTraceContext`, `exportsLowCardinalityProviderAndPaymentMetrics`, and `exhaustedReconciliationAttemptsRemainUnknownForManualInvestigation`.

## 10. Verified failure scenarios

| Scenario | Implemented behavior | Relevant automated evidence |
|---|---|---|
| Provider returns 503 then recovers | Retry with same key; subsequent valid success resolves payment. | `PaymentApiIntegrationTests.retriesTransientProviderServerErrorWithTheSameIdempotencyKey`; `ProviderCallResilienceTests.retriesServerFailureAndReturnsSuccessfulResponse`. |
| Provider response exceeds timeout / connection response is lost | Outcome is not asserted as failed; service records `UNKNOWN` and can reconcile by transaction reference. | `PaymentApiIntegrationTests.delayedProviderResponseProducesUnknownOutcomeAndTimeoutMetric`, `reconcilesUnknownPaymentAfterProviderResponseWasLost`. |
| 429 with eligible `Retry-After` | Retry occurs only if maximum and operation deadline permit; key remains stable. | `PaymentApiIntegrationTests.retriesRateLimitAfterItsRetryAfterDelayAndReusesIdempotencyKey`; `ProviderCallResilienceTests.retriesRateLimitOnlyWhenRetryAfterFitsTheOperationDeadline`. |
| 429 with missing/over-limit/unusable retry delay | No retry; result remains `CREATED` with rate-limit response. A syntactically valid response header may still be forwarded if within the controller's safe forwarding bound. | `PaymentApiIntegrationTests.doesNotRetryRateLimitWhenRetryAfterExceedsConfiguredMaximum`; `ProviderCallResilienceTests.returnsRateLimitWithoutRetryWhenRetryAfterIsMissingOrExceedsMaximum`. |
| Confirmed decline / invalid request | A valid 422 decline becomes `FAILED`; provider request rejection is not retried and maps to a gateway error. | `PaymentApiIntegrationTests.confirmedProviderDeclineIsRecordedWithoutRetry`, `permanentProviderRequestRejectionIsNotRetried`; `ProviderPaymentIntegrationTests.permanentFailureIsStoredAndReplayed`. |
| Provider lookup returns not found | Payment remains `UNKNOWN`; another durable attempt is scheduled. | `PaymentApiIntegrationTests.schedulesAnotherReconciliationAttemptWhenProviderHasNoRecordYet`. |
| Worker lease expires or recovery workers race | Expired work can be reclaimed; fencing prevents old worker completion; recovery creates one state transition and attempt under concurrent workers. | API expired-lease tests and `PaymentRecoveryRestartIntegrationTests.concurrentRecoveryWorkersCreateOnlyOneTransitionAndAttempt`. |
| Reconciliation attempt budget is exhausted | Attempt is marked `MANUAL`; payment remains `UNKNOWN`; gauge/counter evidence is emitted. | `PaymentApiIntegrationTests.exhaustedReconciliationAttemptsRemainUnknownForManualInvestigation`, `expiredFinalLeaseIsCountedAsExhaustedOnce`. |
| `CONNECTION_FAILURE` local scenario | It is a deterministic provider HTTP 502, not a TCP/socket-level connection fault. | `ProviderPaymentIntegrationTests.connectionFailureIsNotPersisted`; [failure-scenarios.md](failure-scenarios.md). Separate WireMock empty-response tests cover ambiguous response loss. |

The mock provider also implements `SUCCESS`, `SLOW_RESPONSE`, `TEMPORARY_FAILURE`, `PERMANENT_FAILURE`, `SUCCESS_WITH_LOST_RESPONSE`, `RATE_LIMITED`, and `UNAUTHORIZED`. Scenario selection is global to the local mock and can affect concurrent demo calls. An available scenario is not, by itself, evidence that every branch has an end-to-end payment-service test.

## 11. Test results

**Fresh verification run in this review:** `./mvnw -B verify` completed with `BUILD SUCCESS` (39.211 s).

| Module | Tests | Failures | Errors | Skipped |
|---|---:|---:|---:|---:|
| `payment-service` | 46 | 0 | 0 | 0 |
| `mock-payment-provider` | 11 | 0 | 0 | 0 |
| **Total** | **57** | **0** | **0** | **0** |

Payment-service suites were `PaymentApiIntegrationTests` (29), `PaymentRecoveryRestartIntegrationTests` (3), `PaymentStateMachineTests` (2), `ProviderCallResilienceTests` (9), and `JwtAuthenticationIntegrationTests` (3). Provider suite: `ProviderPaymentIntegrationTests` (11). Integration tests use PostgreSQL Testcontainers; payment-service provider interactions use WireMock and JWT tests use a local issuer/JWKS fixture. This test run is functional evidence only; it is not a benchmark, certification, or proof of behavior under production load.

Coverage figures in `testing.md` are documented as coming from clean verification plus a subsequent `verify` because JaCoCo appends execution data. They were not independently recomputed as part of this test run and are intentionally not restated as fresh results here.

## 12. Known limitations

- Synchronous provider calls occupy request threads; a timeout cannot cancel provider-side work.
- Provider durability/idempotency guarantees are represented by a mock and must be confirmed for any real provider. Database/provider effects are not an atomic transaction and exactly-once distributed execution is not claimed.
- The mock `CONNECTION_FAILURE` scenario is HTTP 502. A WireMock empty-response test verifies ambiguous response recovery, but the mock scenario itself is not a socket-level network-fault simulator.
- `MANUAL` reconciliation cases stay `UNKNOWN`; there is no operator queue, audited resolution/replay endpoint, or built-in safe manual update workflow.
- Non-local JWT checks use a local test issuer/JWKS fixture, not a production identity provider. Production issuer/JWKS, TLS termination, secrets, key rotation, network controls, and operational thresholds require deployment-specific validation.
- The provider response byte limit does not cover OAuth token responses.
- Reconciliation tests invoke the worker deterministically; they do not rely on wall-clock scheduler waits. Restart tests use the same persistent PostgreSQL Testcontainer, not a real database/network outage.
- The API-level mapping for circuit/bulkhead admission and OAuth token retrieval failure has additional evidence gaps called out in `article-notes.md` / `testing.md`.
- Example alert rules need deployment-specific thresholds/routes. No production dashboard, performance benchmark, reliability statistic, or production certification is included.

**Evidence:** [README.md](../README.md), [architecture-decisions.md](architecture-decisions.md), [failure-scenarios.md](failure-scenarios.md), [testing.md](testing.md), [security.md](security.md), and current implementation/tests cited above.

## 13. Public documentation references

These are general upstream references for the technologies used; they do not independently verify this repository's behavior:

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
