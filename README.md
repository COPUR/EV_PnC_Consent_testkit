# EV_PnC_Consent_testkit

End-to-end and conformance test suite for the **EV Owners Roaming Consent** platform and **EV PnC MVP Acceptance** (`RC-CAT-*`, `RC-GRANT-*`, `RC-REC-*`, `RC-TEN-*`, `RC-GATE-*`, `RC-LEGAL-*`, `RC-SFG-*`, `RC-REV-*`, `RC-RIGHTS-*`, `RC-SRC-*`, `RC-CON-*`, `RC-NFR-*`, `@mvp @evpnc`).

## Scope

- **Gherkin Conformance & MVP Acceptance Harness (Single Runner: `GherkinStepExecutor`)**:
  - 4 roaming consent `.feature` suites (`features/*.feature`, 31 `RC-*` invariants)
  - 6 verbatim EV PnC v1.1 + TOGAF ADM Iteration 1 `.feature` suites (`features/evpnc/*.feature` + `features/evpnc/adm/*.feature`, 25 expanded scenarios; `v0.1` executes the 2 `@p0` journeys end-to-end against digest-pinned Testcontainers **PostgreSQL**, **Kafka**, **Redis**, and **WireMock** asserting CloudEvents headers `ce_id`, `ce_type`, `traceparent`, `mandateid`, plus the `@adm-g @p1 @mvp-v0.1` contract check while freezing `v0.2+` / non-`v0.1` ADM phases)
- **Contract Parity & Gherkin Quality Verification (`ContractParityTest`, `GherkinQualityAnalyzer`)**: Validates alignment with `EV_PnC_Consent_contracts` (`OpenAPI /v1/decisions/evaluate`, `AsyncAPI`, CloudEvents headers, RFC 9457 `ProblemDetails`, JSON Schemas), `EV_PnC_Consent_decision` (`@adm-g` contract verification), and `EV_PNC_hub-contracts/specs/*/acceptance`.
- **Shippability Scorer (`ShippabilityScoreCalculator`)**: ADR-0021 zero-Python compliant scorer supporting `--by-phase` TOGAF ADM phase reporting and producing `build/reports/cucumber/cucumber.json`, `build/reports/score/score.md`, and `build/reports/score/score.json`. Reference v1.1 docs live under `docs/gherkin/`.
- **PDP Load Test (`load/pdp-load.k6.js`)**: k6 arrival-rate ramp (`1,000` to `2,000 req/s`, `p(95) <= 50 ms`, `Bearer` JWT via `PDP_BEARER_TOKEN` or OIDC token acquisition, targeting `/v1/decisions/evaluate`).
- **Live Ephemeral Namespace E2E (`EphemeralNamespaceConfig`, `LiveEphemeralE2eRunner`, `k8s/ephemeral-e2e-job.yaml`)**: Runs CON-33 (TK-5) conformance scenarios against deployed `registry`, `decision`, Kafka, and `EV_PNC_simulator` hub mocks in an ephemeral Kubernetes staging namespace (`con-e2e-*` / `evpnc-e2e-*`), failing closed on non-ephemeral or unhealthy targets.

## Tech Stack

- Java 26 (`JavaLanguageVersion.of(26)`), Gradle `9.8.2`, JUnit 5, Testcontainers (`PostgreSQL`, `Kafka`, `Redis`), WireMock, Checkstyle (`maxWarnings = 0`), JaCoCo (`>= 85%` `LINE` gate), k6, zero Kotlin / zero Python (`ADR-0012` / `ADR-0021`).

## Run Conformance, Acceptance, and Score

```bash
./gradlew clean check --no-daemon
./gradlew score --no-daemon
k6 run -e PDP_BASE_URL=http://localhost:8080 -e PDP_BEARER_TOKEN="$PDP_BEARER_TOKEN" load/pdp-load.k6.js
```

## Ownership

Owning squad: **CON Consent** (`consent-agent`, Kaneo board `CON`) · QA · Visibility: public · Wave 1.

## DORA Baseline

- First merged PR: `#2` (`2026-10-27T20:44:16Z`, `Add CI auditor workflow and .gitleaks.toml`)
- Latest merged PR recorded at baseline: `#13` (`2026-12-16T02:16:22Z`, `CON-50`)
- Merged PR count: `8` over `49.23` days (`1.14` merges/week; first PR lead time `34.12h`, median lead time `0.66h`)

## License

Apache-2.0
