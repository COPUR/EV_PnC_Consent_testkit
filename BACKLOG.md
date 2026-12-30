# EV_PnC_Consent_testkit — Backlog

## Completed (Wave 1)
- [x] **TK-1 (Gherkin Conformance Suite)**: Authored 4 `.feature` files under `features/` covering all 31 `RC-*` invariants (`consent_lifecycle`, `roaming_decision_gate`, `revocation_propagation_sla <= 15 min`, `data_subject_rights`) executed by Java 26 JUnit 5 `GherkinConformanceTest`.
- [x] **TK-2 (Contract Parity Verification)**: Implemented `ContractParityTest` verifying `EV_PnC_Consent_contracts` OpenAPI/AsyncAPI/JSON Schema parity (`ev.consent.grant-changed.v1`, `ev.consent.grant-event-logged.v1`, `ev.consent.decision-logged.v1`, CloudEvents headers).
- [x] **TK-3 (k6 PDP Load Script)**: Implemented `load/pdp-load.k6.js` ramping `1,000 -> 2,000 req/s` with `p(95)<50` threshold (`RC-NFR-001`).
- [x] **TK-4 (CI & Repo Hygiene)**: Added SHA-pinned `.github/workflows/ci.yml`, pinned `auditor.yml`, `CODEOWNERS`, `CLAUDE.md`, Checkstyle (`maxWarnings = 0`), and `.gitignore` guardrails.

## Next Waves (Wave 2–3)
- [x] **TK-5 (Live Ephemeral Namespace E2E)**: Run Gherkin conformance scenarios against deployed `registry`, `decision`, Kafka, and `EV_PNC_simulator` hub mocks in Kubernetes staging (`EphemeralNamespaceConfig`, `LiveEphemeralE2eRunner`, `k8s/ephemeral-e2e-job.yaml`, `.github/workflows/ephemeral-k8s-e2e.yml`).
- [ ] **TK-6 (DAST & Dependency Scan)**: Integrate OWASP ZAP baseline scan in nightly CI pipeline.
