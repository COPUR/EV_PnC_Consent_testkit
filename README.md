# EV_PnC_Consent_testkit

End-to-end and conformance test suite for the **EV Owners Roaming Consent** platform (`RC-CAT-*`, `RC-GRANT-*`, `RC-REC-*`, `RC-TEN-*`, `RC-GATE-*`, `RC-LEGAL-*`, `RC-SFG-*`, `RC-REV-*`, `RC-RIGHTS-*`, `RC-SRC-*`, `RC-CON-*`, `RC-NFR-*`).

## Scope

- **Gherkin Conformance Harness (31 `RC-*` Invariants)**: Java 26 + JUnit 5 `@TestFactory` runner executing 4 Gherkin `.feature` suites under `features/`:
  - `features/consent_lifecycle.feature` (`RC-CAT-001..003`, `RC-GRANT-001..003`, `RC-REC-001`, `RC-TEN-001..002`)
  - `features/roaming_decision_gate.feature` (`RC-GATE-001..004`, `RC-LEGAL-001..003`, `RC-SFG-001`, `RC-NFR-001`)
  - `features/revocation_propagation_sla.feature` (`RC-REV-001..005`, `RC-NFR-002`, `RC-NFR-003`)
  - `features/data_subject_rights.feature` (`RC-RIGHTS-001..004`, `RC-SRC-001`, `RC-CON-001`)
- **Contract Parity Verification (`ContractParityTest`)**: Validates alignment with `EV_PnC_Consent_contracts` (`ev.consent.grant-changed.v1`, `ev.consent.grant-event-logged.v1`, `ev.consent.decision-logged.v1`, CloudEvents headers, OpenAPI enums, RFC 9457 `ProblemDetails`, and JSON Schemas).
- **PDP Load Test (`load/pdp-load.k6.js`)**: k6 arrival-rate ramp from `1,000` to `2,000 req/s` asserting `p(95)<50` ms and `< 1%` error rate against `POST /v1/decisions:evaluate`.

## Tech Stack

- Java 26 (`JavaLanguageVersion.of(26)`), Gradle `9.8.2`, JUnit 5, AssertJ, Checkstyle (`maxWarnings = 0`), k6, zero Kotlin (`ADR-0012 rev 0.4`).

## Run Conformance and Load Tests

```bash
./gradlew clean check --no-daemon
k6 run -e PDP_BASE_URL=http://localhost:8080 load/pdp-load.k6.js
```

## Ownership

Owning squad: **CON Consent** (`consent-agent`, Kaneo board `CON`) · QA · Visibility: public · Wave 1.

## License

Apache-2.0
