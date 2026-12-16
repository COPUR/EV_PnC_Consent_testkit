package com.evpnc.consent.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Verifies contract parity against {@code EV_PnC_Consent_contracts} (OpenAPI, AsyncAPI, JSON Schemas).
 */
class ContractParityTest {

    private static final List<String> REQUIRED_TOPICS = List.of(
            "ev.consent.grant-changed.v1",
            "ev.consent.grant-event-logged.v1",
            "ev.consent.decision-logged.v1",
            "ev.consent.safeguard-changed.v1",
            "ev.consent.notice-published.v1",
            "ev.consent.rights-request-changed.v1",
            "ev.consent.revocation-propagation.v1");

    private static final List<String> REQUIRED_CLOUD_EVENTS_HEADERS = List.of(
            "ce_id",
            "ce_specversion",
            "ce_type",
            "ce_source",
            "ce_time",
            "ce_subject",
            "traceparent",
            "correlationid",
            "dataclass",
            "tenant_id");

    private static final List<String> REQUIRED_SHARED_ENUMS = List.of(
            "ROAMING_TOKEN_SYNC",
            "TOKEN_UID",
            "EMAID_CONTRACT_REF",
            "GRANT_AND_SAFEGUARD_VALID",
            "DATA_CATEGORY_NOT_CONSENTED",
            "NO_VALID_SAFEGUARD",
            "SAFEGUARD_SUSPENDED",
            "GRANT_REVOKED",
            "GRANT_EXPIRED");

    @Test
    void verifiesParityWithContractsRepositoryWhenAvailableAndLocalManifest() throws IOException {
        Optional<Path> contractsRoot = resolveContractsRepo();
        if (contractsRoot.isPresent()) {
            Path root = contractsRoot.get();
            String asyncApi = Files.readString(
                    root.resolve("asyncapi/roaming-consent-events-v1.yaml"),
                    StandardCharsets.UTF_8);
            String openApi = Files.readString(
                    root.resolve("openapi/consent-v1.yaml"),
                    StandardCharsets.UTF_8);
            String decisionSchema = Files.readString(
                    root.resolve("schemas/decision.schema.json"),
                    StandardCharsets.UTF_8);
            String receiptSchema = Files.readString(
                    root.resolve("schemas/consent-receipt.schema.json"),
                    StandardCharsets.UTF_8);
            String auditSchema = Files.readString(
                    root.resolve("schemas/audit-record.schema.json"),
                    StandardCharsets.UTF_8);

            for (String topic : REQUIRED_TOPICS) {
                assertThat(asyncApi).contains(topic);
            }
            for (String header : REQUIRED_CLOUD_EVENTS_HEADERS) {
                assertThat(asyncApi).contains(header);
            }
            assertThat(asyncApi).contains("urn:evpnc:service:consent-registry");
            assertThat(asyncApi).contains("urn:evpnc:service:consent-decision");

            for (String symbol : REQUIRED_SHARED_ENUMS) {
                assertThat(openApi).contains(symbol);
            }
            assertThat(openApi).contains("ProblemDetails");
            assertThat(openApi).contains("/v1/decisions/evaluate");
            assertThat(decisionSchema).contains("ttlSeconds", "failClosed", "PERMIT", "DENY");
            assertThat(receiptSchema).contains("ISO/IEC TS 27560", "jws");
            assertThat(auditSchema).contains("prevHash", "recordHash", "wormAnchor");
        }

        // Always verify bundled k6 load test, testkit invariant registry, and MVP feature parity even in isolated CI.
        Path k6Script = Path.of("load/pdp-load.k6.js");
        assertThat(Files.isRegularFile(k6Script)).isTrue();
        String k6Content = Files.readString(k6Script, StandardCharsets.UTF_8);
        assertThat(k6Content).contains(
                "ramping-arrival-rate",
                "1000",
                "2000",
                "p(95)<50",
                "p(95)<=50",
                "/v1/decisions/evaluate",
                "Authorization",
                "Bearer ${bearerToken}");
        assertThat(InvariantRegistry.REQUIRED_SET).hasSize(31);

        Optional<Path> hubContractsRoot = resolveHubContractsRepo();
        if (hubContractsRoot.isPresent()) {
            Path specs = hubContractsRoot.get().resolve("specs");
            assertThat(Files.isRegularFile(
                    specs.resolve("hubject/acceptance/opcp-contract-provisioning.feature"))).isTrue();
            assertThat(Files.isRegularFile(
                    specs.resolve("gireve/acceptance/pncp-contract-certificate.feature"))).isTrue();
        }
    }

    @Test
    void verifiesPdpLoadScriptAuthRampAndSloThresholds() throws IOException {
        Path k6Script = Path.of("load/pdp-load.k6.js");
        assertThat(Files.isRegularFile(k6Script)).isTrue();
        String k6Content = Files.readString(k6Script, StandardCharsets.UTF_8);

        // Bearer JWT authentication (direct env token or OIDC setup) without hardcoded credentials.
        assertThat(k6Content).contains(
                "export function setup()",
                "PDP_BEARER_TOKEN",
                "OIDC_TOKEN_URL",
                "OIDC_ISSUER_URL",
                "Authorization",
                "Bearer ${bearerToken}",
                "X-Tenant-Id");
        assertThat(k6Content).doesNotContain("eyJ");

        // Arrival-rate ramp >= 1,000 rps and p95 <= 50 ms latency + error thresholds.
        assertThat(k6Content).contains(
                "ramping-arrival-rate",
                "1000",
                "2000",
                "p(95)<50",
                "p(95)<=50",
                "http_reqs{endpoint:pdp_evaluate}",
                "http_req_failed",
                "/v1/decisions/evaluate");
    }

    @Test
    void detectsOpenApiControllerDriftAndSupportsV11OutcomeAliases() throws IOException {
        Path tmpRepo = Files.createTempDirectory("decision-contract-probe");
        Path pkgDir = tmpRepo.resolve("src/main/java/com/evpnc/consent/decision/api");
        Files.createDirectories(pkgDir);

        String sampleYaml = """
                openapi: 3.1.0
                paths:
                  /v1/grants:
                    get:
                      operationId: listGrants
                  /v1/decisions/evaluate:
                    post:
                      operationId: evaluateConsentDecision
                """;
        Set<String> ops = EvPncAcceptanceStack.parseOpenApiOperations(sampleYaml);
        assertThat(ops).containsExactlyInAnyOrder("GET /v1/grants", "POST /v1/decisions/evaluate");

        // Case 1: EV-GAP-01 mismatch (/v1/decisions:evaluate + undocumented projection endpoint)
        Files.writeString(pkgDir.resolve("DecisionController.java"), """
                package com.evpnc.consent.decision.api;
                @RestController
                @RequestMapping("/v1")
                public class DecisionController {
                    @PostMapping("/decisions:evaluate")
                    public void evaluate() {}
                    @PostMapping("/projections/grants")
                    public void project() {}
                }
                """, StandardCharsets.UTF_8);

        Set<String> legacyRoutes = EvPncAcceptanceStack.scanSpringRestControllers(tmpRepo);
        EvPncAcceptanceStack.ContractAuditResult gapResult = EvPncAcceptanceStack.evaluateContractParity(
                "EV_PnC_Consent_decision",
                "openapi/consent-v1.yaml",
                ops,
                Set.of("POST /v1/decisions/evaluate"),
                legacyRoutes);
        assertThat(gapResult.missingDocumentedOperations()).containsExactly("POST /v1/decisions/evaluate");
        assertThat(gapResult.undocumentedOperations()).containsExactlyInAnyOrder(
                "POST /v1/decisions:evaluate", "POST /v1/projections/grants");

        // Case 2: Fully OpenAPI-aligned controller
        Files.writeString(pkgDir.resolve("DecisionController.java"), """
                package com.evpnc.consent.decision.api;
                @RestController
                @RequestMapping("/v1")
                public class DecisionController {
                    @PostMapping("/decisions/evaluate")
                    public void evaluate() {}
                }
                """, StandardCharsets.UTF_8);
        Set<String> alignedRoutes = EvPncAcceptanceStack.scanSpringRestControllers(tmpRepo);
        EvPncAcceptanceStack.ContractAuditResult cleanResult = EvPncAcceptanceStack.evaluateContractParity(
                "EV_PnC_Consent_decision",
                "openapi/consent-v1.yaml",
                ops,
                Set.of("POST /v1/decisions/evaluate"),
                alignedRoutes);
        assertThat(cleanResult.missingDocumentedOperations()).isEmpty();
        assertThat(cleanResult.undocumentedOperations()).isEmpty();

        // Outcome mapping + v1.1 outcome assertions
        GherkinStepExecutor exec = new GherkinStepExecutor();
        exec.setLastHttpStatus(201);
        exec.executeStep("the request is accepted");
        exec.setLastHttpStatus(409);
        exec.executeStep("the request is rejected as a conflict");
        exec.setLastHttpStatus(403);
        exec.executeStep("the request is forbidden");
        exec.setLastHttpStatus(422);
        exec.executeStep("the request is rejected");
        exec.setLastHttpStatus(401);
        exec.executeStep("the request is unauthenticated");
        exec.setLastHttpStatus(402);
        exec.executeStep("the request is declined");
        exec.executeStep("the response status is 402");
        assertThatThrownBy(() -> GherkinStepExecutor.mapOutcomeToExpectedStatus("unknown"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new EvPncAcceptanceStack.CrossRepoUnavailableException("absent").getMessage())
                .isEqualTo("absent");
    }

    private static Optional<Path> resolveHubContractsRepo() {
        String configured = System.getProperty("evpnc.hubcontracts.dir");
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured);
            if (Files.isDirectory(p)) {
                return Optional.of(p);
            }
        }
        Path sibling = Path.of("../EV_PNC_hub-contracts");
        if (Files.isDirectory(sibling) && Files.isDirectory(sibling.resolve("specs"))) {
            return Optional.of(sibling);
        }
        return Optional.empty();
    }

    private static Optional<Path> resolveContractsRepo() {
        String configured = System.getProperty("evpnc.contracts.dir");
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured);
            if (Files.isDirectory(p)) {
                return Optional.of(p);
            }
        }
        for (Path candidate : List.of(
                Path.of("../EV_PnC_Consent_contracts"),
                Path.of("/Users/alicopur/.cache/pnc-build/EV_PnC_Consent_contracts"))) {
            if (Files.isDirectory(candidate) && Files.isRegularFile(candidate.resolve("openapi/consent-v1.yaml"))) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }
}
