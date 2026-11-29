# EV_PnC_Consent_testkit — Active TODO Checklist

- [x] Author 4 Gherkin `.feature` files under `features/` covering all 31 `RC-*` invariants.
- [x] Build Java 26 Gradle JUnit 5 conformance runner (`GherkinConformanceTest`) and contract parity check (`ContractParityTest`) with zero Kotlin.
- [x] Add `load/pdp-load.k6.js` (`1,000 -> 2,000 req/s`, `p(95)<50`).
- [x] Verify `./gradlew clean check --no-daemon` passes 100% green and clean `.gradle`/`build` afterwards.
- [ ] Wire live Testcontainers / ephemeral K8s target mode in Wave 2.
