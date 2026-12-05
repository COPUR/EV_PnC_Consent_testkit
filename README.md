# EV_PnC_Consent_testkit

End-to-end and conformance test suite for the **EV Owners Roaming Consent** platform and **EV PnC MVP Acceptance** (`RC-CAT-*`, `RC-GRANT-*`, `RC-REC-*`, `RC-TEN-*`, `RC-GATE-*`, `RC-LEGAL-*`, `RC-SFG-*`, `RC-REV-*`, `RC-RIGHTS-*`, `RC-SRC-*`, `RC-CON-*`, `RC-NFR-*`, `@mvp @evpnc`).

## Scope

- **Gherkin Conformance & MVP Acceptance Harness (Single Runner: `GherkinStepExecutor`)**:
  - 4 roaming consent `.feature` suites (`features/*.feature`, 31 `RC-*` invariants)
  - 4 verbatim EV PnC MVP `.feature` suites (`features/evpnc/*.feature`, 11 definitions / 13 expanded scenarios; `v0.1` executes the 2 `@p0` journeys end-to-end against Testcontainers **PostgreSQL**, **Kafka**, **Redis**, and **WireMock** and verifies CloudEvents headers `ce_id`, `ce_type`, `traceparent`, `mandateid`)
- **Contract Parity Verification (`ContractParityTest`)**: Validates alignment with `EV_PnC_Consent_contracts` (`OpenAPI /v1/decisions/evaluate`, `AsyncAPI`, CloudEvents headers, RFC 9457 `ProblemDetails`, JSON Schemas) and `EV_PNC_hub-contracts/specs/*/acceptance`.
- **Shippability Scorer (`ShippabilityScoreCalculator`)**: ADR-0021 zero-Python compliant scorer producing `build/reports/cucumber/cucumber.json`, `build/reports/score/score.md`, and `build/reports/score/score.json`.
- **PDP Load Test (`load/pdp-load.k6.js`)**: k6 arrival-rate ramp (`1,000` to `2,000 req/s`, `p(95)<50 ms`).

## Tech Stack

- Java 26 (`JavaLanguageVersion.of(26)`), Gradle `9.8.2`, JUnit 5, Testcontainers (`PostgreSQL`, `Kafka`, `Redis`), WireMock, Checkstyle (`maxWarnings = 0`), JaCoCo (`>= 85%` `LINE` gate), k6, zero Kotlin / zero Python (`ADR-0012` / `ADR-0021`).

## Run Conformance, Acceptance, and Score

```bash
./gradlew clean check --no-daemon
./gradlew score --no-daemon
k6 run -e PDP_BASE_URL=http://localhost:8080 load/pdp-load.k6.js
```

## Ownership

Owning squad: **CON Consent** (`consent-agent`, Kaneo board `CON`) · QA · Visibility: public · Wave 1.

## License

Apache-2.0
