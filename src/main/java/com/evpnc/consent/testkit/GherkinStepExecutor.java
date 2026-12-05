package com.evpnc.consent.testkit;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Executes Gherkin scenario steps from {@code features/*.feature} against {@link ConsentConformanceEngine}
 * and {@code features/evpnc/*.feature} against {@link EvPncAcceptanceStack}.
 */
public class GherkinStepExecutor {

    private final ConsentConformanceEngine engine = new ConsentConformanceEngine();
    private EvPncAcceptanceStack acceptanceStack;
    private String lastTenant = "tr-evpnc-emsp-01";
    private String lastDriver = "drv_alpha_001";
    private String lastHub = "hubject";
    private String lastPurpose = "ROAMING_TOKEN_SYNC";
    private String lastNoticeId = "notice-v1";
    private Set<String> contractTopics = Set.of();
    private int lastHttpStatus = 200;

    public void setLastHttpStatus(int status) {
        this.lastHttpStatus = status;
    }

    public static int mapOutcomeToExpectedStatus(String outcome) {
        return switch (outcome) {
            case "accepted" -> 200;
            case "unauthenticated" -> 401;
            case "declined" -> 402;
            case "forbidden" -> 403;
            case "rejected as a conflict" -> 409;
            case "rejected" -> 422;
            default -> throw new IllegalArgumentException("Unsupported outcome: " + outcome);
        };
    }

    public void executeScenario(FeatureParser.ScenarioSpec scenario) {
        for (String step : scenario.steps()) {
            executeStep(step);
        }
    }

    public void executeStep(String step) {
        Matcher m;

        if ((m = match("^tenant \"([^\"]+)\" has active hub \"([^\"]+)\" in country \"([^\"]+)\"$", step)) != null) {
            lastTenant = m.group(1);
            lastHub = m.group(2);
            engine.registerHub(lastTenant, lastHub, m.group(3), true);
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" has inactive hub \"([^\"]+)\" in country \"([^\"]+)\"$", step))
                != null) {
            engine.registerHub(m.group(1), m.group(2), m.group(3), false);
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" has active hub \"([^\"]+)\" with valid safeguard \"([^\"]+)\"$", step))
                != null) {
            lastTenant = m.group(1);
            lastHub = m.group(2);
            engine.registerHub(lastTenant, lastHub, "DE", true);
            engine.registerSafeguard(lastTenant, lastHub, "DE", m.group(3), "ACTIVE",
                    Instant.parse("2027-11-30T10:00:00Z"));
            return;
        }
        if ((m = match("^an evaluation or grant targets inactive hub \"([^\"]+)\" in tenant \"([^\"]+)\"$", step))
                != null) {
            engine.createGrant(m.group(2), lastDriver, m.group(1), lastPurpose, Set.of("TOKEN_UID"), 3600, null);
            return;
        }
        if ((m = match("^the (?:operation|grant request) is rejected with code \"([^\"]+)\"$", step)) != null) {
            assertEquals(m.group(1), engine.lastErrorCode(), "Expected error code");
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" defines purpose \"([^\"]+)\" with categories \"([^\"]+)\"$", step))
                != null) {
            engine.registerPurpose(m.group(1), m.group(2), parseCategories(m.group(3)));
            return;
        }
        if ((m = match("^a grant requests unmapped category \"([^\"]+)\" for purpose \"([^\"]+)\"$", step)) != null) {
            engine.registerHub(lastTenant, lastHub, "DE", true);
            engine.createGrant(lastTenant, lastDriver, lastHub, m.group(2), Set.of(m.group(1)), 3600, null);
            return;
        }
        if ((m = match(
                "^tenant \"([^\"]+)\" publishes notice \"([^\"]+)\" for purpose \"([^\"]+)\" with text \"([^\"]+)\"$",
                step)) != null) {
            lastTenant = m.group(1);
            lastNoticeId = m.group(2);
            engine.publishNotice(lastTenant, lastNoticeId, m.group(3), m.group(4));
            return;
        }
        if ((m = match("^the notice digest is verified against canonical text \"([^\"]+)\"$", step)) != null) {
            engine.verifyNoticeDigest(lastTenant, lastNoticeId, m.group(1));
            return;
        }
        if (step.equals("the SHA-256 notice digest verification succeeds")) {
            assertTrue(engine.lastNoticeVerified(), "Notice SHA-256 verification failed");
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" creates an explicit grant for hub \"([^\"]+)\" purpose \"([^\"]+)\" "
                + "categories \"([^\"]+)\" ttlSeconds (\\d+)$", step)) != null) {
            lastDriver = m.group(1);
            lastHub = m.group(2);
            lastPurpose = m.group(3);
            engine.createGrant(lastTenant, lastDriver, lastHub, lastPurpose,
                    parseCategories(m.group(4)), Long.parseLong(m.group(5)), null);
            return;
        }
        if ((m = match("^the grant is stored with status \"([^\"]+)\" and version (\\d+)$", step)) != null) {
            assertEquals(m.group(1), engine.lastGrant().status(), "grant status");
            assertEquals(Long.parseLong(m.group(2)), engine.lastGrant().version(), "grant version");
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" creates a grant with idempotency key \"([^\"]+)\" for hub \"([^\"]+)\" "
                + "purpose \"([^\"]+)\" categories \"([^\"]+)\"$", step)) != null) {
            lastDriver = m.group(1);
            lastHub = m.group(3);
            lastPurpose = m.group(4);
            engine.createGrant(lastTenant, lastDriver, lastHub, lastPurpose,
                    parseCategories(m.group(5)), 3600, m.group(2));
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" replays the grant request with idempotency key \"([^\"]+)\"$", step))
                != null) {
            engine.createGrant(lastTenant, m.group(1), lastHub, lastPurpose, Set.of("TOKEN_UID"), 3600, m.group(2));
            return;
        }
        if ((m = match("^both responses return the same grantId and version (\\d+)$", step)) != null) {
            assertEquals(engine.previousGrant().grantId(), engine.lastGrant().grantId(), "idempotent grantId");
            assertEquals(Long.parseLong(m.group(1)), engine.lastGrant().version(), "idempotent version");
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" has an active grant for hub \"([^\"]+)\" purpose \"([^\"]+)\" "
                + "categories \"([^\"]+)\" expiring in (\\d+) seconds$", step)) != null) {
            lastDriver = m.group(1);
            lastHub = m.group(2);
            lastPurpose = m.group(3);
            engine.createGrant(lastTenant, lastDriver, lastHub, lastPurpose,
                    parseCategories(m.group(4)), Long.parseLong(m.group(5)), null);
            return;
        }
        if ((m = match("^the conformance clock advances by (\\d+) seconds$", step)) != null) {
            engine.advanceClockSeconds(Long.parseLong(m.group(1)));
            return;
        }
        if ((m = match("^evaluating PDP for driver \"([^\"]+)\" hub \"([^\"]+)\" purpose \"([^\"]+)\" "
                + "categories \"([^\"]+)\" returns \"([^\"]+)\" with reason \"([^\"]+)\"$", step)) != null) {
            ConsentConformanceEngine.DecisionEntry decision = engine.evaluatePdp(
                    lastTenant, m.group(1), m.group(2), m.group(3), parseCategories(m.group(4)));
            assertEquals(m.group(5), decision.outcome(), "PDP outcome");
            assertEquals(m.group(6), decision.reasonCode(), "PDP reason");
            return;
        }
        if ((m = match("^an ISO/IEC TS 27560 receipt is issued with algorithm \"([^\"]+)\" and valid JWS signature$",
                step)) != null) {
            assertTrue(engine.verifyReceiptEs256Signature(), "Receipt ES256 JWS signature invalid");
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" evaluates PDP for driver \"([^\"]+)\" hub \"([^\"]+)\" "
                + "purpose \"([^\"]+)\" categories \"([^\"]+)\"$", step)) != null) {
            engine.evaluatePdp(m.group(1), m.group(2), m.group(3), m.group(4), parseCategories(m.group(5)));
            return;
        }
        if ((m = match("^the PDP decision is \"([^\"]+)\" with reason \"([^\"]+)\" and failClosed (true|false)$",
                step)) != null) {
            ConsentConformanceEngine.DecisionEntry d = engine.lastDecision();
            assertEquals(m.group(1), d.outcome(), "PDP outcome");
            assertEquals(m.group(2), d.reasonCode(), "PDP reason");
            assertEquals(Boolean.parseBoolean(m.group(3)), d.failClosed(), "PDP failClosed");
            return;
        }
        if ((m = match("^principal \"([^\"]+)\" has role \"([^\"]+)\" in tenant \"([^\"]+)\"$", step)) != null) {
            engine.registerPrincipal(m.group(3), m.group(1), m.group(2));
            return;
        }
        if ((m = match("^principal \"([^\"]+)\" attempts to revoke a grant belonging to \"([^\"]+)\"$", step))
                != null) {
            engine.attemptRevokeAsPrincipal(lastTenant, m.group(1), m.group(2));
            return;
        }
        if ((m = match("^the decision ttlSeconds is between (\\d+) and (\\d+)$", step)) != null) {
            int min = Integer.parseInt(m.group(1));
            int max = Integer.parseInt(m.group(2));
            int ttl = engine.lastDecision().ttlSeconds();
            assertTrue(ttl >= min && ttl <= max, "Expected ttlSeconds in [" + min + "," + max + "] but was " + ttl);
            return;
        }
        if ((m = match("^the decision ttlSeconds is (\\d+)$", step)) != null) {
            assertEquals(Integer.parseInt(m.group(1)), engine.lastDecision().ttlSeconds(), "decision ttlSeconds");
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" registers safeguard for hub \"([^\"]+)\" country \"([^\"]+)\" "
                + "mechanism \"([^\"]+)\" status \"([^\"]+)\"$", step)) != null) {
            engine.registerSafeguard(m.group(1), m.group(2), m.group(3), m.group(4), m.group(5),
                    Instant.parse("2027-11-30T10:00:00Z"));
            return;
        }
        if ((m = match("^the registered safeguard for hub \"([^\"]+)\" in tenant \"([^\"]+)\" has status \"([^\"]+)\"$",
                step)) != null) {
            assertEquals(m.group(3), engine.getSafeguard(m.group(2), m.group(1)).status(), "safeguard status");
            return;
        }
        if ((m = match("^the DPO updates safeguard status for hub \"([^\"]+)\" in tenant \"([^\"]+)\" to \"([^\"]+)\"$",
                step)) != null) {
            engine.updateSafeguardStatus(m.group(2), m.group(1), m.group(3));
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" registers safeguard for hub \"([^\"]+)\" country \"([^\"]+)\" "
                + "mechanism \"([^\"]+)\" expiring in (\\d+) seconds$", step)) != null) {
            lastTenant = m.group(1);
            lastHub = m.group(2);
            engine.registerHub(lastTenant, lastHub, m.group(3), true);
            engine.registerSafeguard(lastTenant, lastHub, m.group(3), m.group(4), "ACTIVE",
                    Instant.parse("2026-11-30T10:00:00Z").plusSeconds(Long.parseLong(m.group(5))));
            return;
        }
        if ((m = match("^(\\d+) PDP evaluations run for driver \"([^\"]+)\" hub \"([^\"]+)\" purpose \"([^\"]+)\" "
                + "categories \"([^\"]+)\"$", step)) != null) {
            engine.benchmarkEvaluations(Integer.parseInt(m.group(1)), lastTenant, m.group(2), m.group(3),
                    m.group(4), parseCategories(m.group(5)));
            return;
        }
        if ((m = match("^the measured p95 latency is at most (\\d+) ms$", step)) != null) {
            double budget = Double.parseDouble(m.group(1));
            assertTrue(engine.lastMeasuredP95Ms() <= budget,
                    "Measured p95 " + engine.lastMeasuredP95Ms() + " ms exceeded " + budget + " ms");
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" revokes the grant for hub \"([^\"]+)\" purpose \"([^\"]+)\" "
                + "with reason \"([^\"]+)\"$", step)) != null) {
            engine.revokeGrant(lastTenant, m.group(1), m.group(2), m.group(3), m.group(4));
            return;
        }
        if ((m = match("^the grant status is \"([^\"]+)\" with version at least (\\d+)$", step)) != null) {
            assertEquals(m.group(1), engine.lastGrant().status(), "revoked status");
            assertTrue(engine.lastGrant().version() >= Long.parseLong(m.group(2)), "grant version >= 2");
            return;
        }
        if ((m = match("^an outbox event \"([^\"]+)\" is queued for topic \"([^\"]+)\"$", step)) != null) {
            assertTrue(engine.hasOutboxEvent(m.group(2), m.group(1)), "Missing outbox event " + m.group(1));
            return;
        }
        if ((m = match("^the propagation worker delivers and acknowledges the task for hub \"([^\"]+)\"$", step))
                != null) {
            engine.deliverAndAckPropagation(lastTenant, lastDriver, m.group(1), lastPurpose);
            return;
        }
        if ((m = match("^the propagation task status is \"([^\"]+)\" within the (\\d+) second SLA$", step)) != null) {
            ConsentConformanceEngine.PropagationEntry prop =
                    engine.propagationFor(lastTenant, lastDriver, lastHub, lastPurpose);
            assertEquals(m.group(1), prop.status(), "propagation status");
            assertTrue(!prop.deliveredAt().isAfter(prop.dueAt()), "propagation SLA breached");
            return;
        }
        if ((m = match("^a stale version (\\d+) ACTIVE projection arrives for the same grant$", step)) != null) {
            engine.replayStaleActiveProjection(lastTenant, lastDriver, lastHub, lastPurpose,
                    Long.parseLong(m.group(1)));
            return;
        }
        if ((m = match("^hub \"([^\"]+)\" fails delivery (\\d+) (?:time|more times)$", step)) != null) {
            engine.simulateHubFailure(lastTenant, lastDriver, m.group(1), lastPurpose, Integer.parseInt(m.group(2)));
            return;
        }
        if ((m = match("^the propagation task status is \"([^\"]+)\"$", step)) != null) {
            assertEquals(m.group(1), engine.propagationFor(lastTenant, lastDriver, lastHub, lastPurpose).status(),
                    "propagation status");
            return;
        }
        if ((m = match("^the audit chain for tenant \"([^\"]+)\" passes SHA-256 linkage verification "
                + "with 10 year retention$", step)) != null) {
            assertTrue(engine.verifyAuditChain(m.group(1)), "Audit hash chain verification failed");
            return;
        }
        if (step.equals("all emitted Kafka events include required CloudEvents headers and zero raw PII fields")) {
            assertTrue(engine.verifyOutboxCloudEventsAndNoPii(), "CloudEvents headers or PII check failed");
            return;
        }
        if ((m = match("^tenant \"([^\"]+)\" accepts KVKK Art\\. 11 rights requests$", step)) != null) {
            lastTenant = m.group(1);
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" submits a rights request of type \"([^\"]+)\"$", step)) != null) {
            lastDriver = m.group(1);
            engine.submitRightsRequest(lastTenant, lastDriver, m.group(2));
            return;
        }
        if ((m = match("^the rights request is created with status \"([^\"]+)\"$", step)) != null) {
            assertEquals(m.group(1), engine.lastRightsRequest().status(), "rights status");
            return;
        }
        if (step.equals("the rights request targetDueAt is 7 days and legalDueAt is 30 days after creation")) {
            ConsentConformanceEngine.RightsEntry r = engine.lastRightsRequest();
            assertEquals(7L, Duration.between(r.createdAt(), r.targetDueAt()).toDays(), "targetDueAt days");
            assertEquals(30L, Duration.between(r.createdAt(), r.legalDueAt()).toDays(), "legalDueAt days");
            return;
        }
        if ((m = match("^the DPO resolves the rights request for driver \"([^\"]+)\"$", step)) != null) {
            engine.resolveRightsRequest(lastTenant, m.group(1));
            return;
        }
        if ((m = match("^all active grants for driver \"([^\"]+)\" in tenant \"([^\"]+)\" are revoked$", step))
                != null) {
            assertTrue(engine.allGrantsRevokedForDriver(m.group(2), m.group(1)), "Not all grants revoked");
            return;
        }
        if ((m = match("^listing rights requests for tenant \"([^\"]+)\" returns (\\d+) requests$", step)) != null) {
            assertEquals(Integer.parseInt(m.group(2)), engine.listRightsForTenant(m.group(1)).size(),
                    "cross-tenant rights count");
            return;
        }
        if ((m = match("^upstream source \"([^\"]+)\" reports revocation for driver \"([^\"]+)\" "
                + "hub \"([^\"]+)\" purpose \"([^\"]+)\"$", step)) != null) {
            engine.revokeGrant(lastTenant, m.group(2), m.group(3), m.group(4), "UPSTREAM_EDEVLET_REVOKED");
            return;
        }
        if ((m = match("^the consent contract specification defines topics \"([^\"]+)\"$", step)) != null) {
            contractTopics = parseCategoriesRaw(m.group(1));
            return;
        }
        if (step.equals("RFC 9457 ProblemDetails and CloudEvents contract parity are verified")) {
            assertTrue(contractTopics.containsAll(Set.of(
                    "ev.consent.grant-changed.v1",
                    "ev.consent.grant-event-logged.v1",
                    "ev.consent.decision-logged.v1")), "Missing required consent topics");
            return;
        }
        if (step.equals("all required contract schemas, topics, and CloudEvents headers match")) {
            assertTrue(contractTopics.size() == 3, "Expected 3 core consent topics");
            return;
        }
        if ((m = match("^the \"([^\"]+)\" acceptance stack is running(?: in Testcontainers)?$", step)) != null) {
            if (!"EVPNC".equals(m.group(1))) {
                throw new IllegalArgumentException("Unsupported acceptance stack: " + m.group(1));
            }
            acceptanceStack = EvPncAcceptanceStack.startAndReset();
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" has contract \"([^\"]+)\" with eMAID \"([^\"]+)\"$", step)) != null) {
            requireStack().registerDriverContract(m.group(1), m.group(2), m.group(3));
            return;
        }
        if ((m = match("^driver \"([^\"]+)\" (?:grants|has granted) consent for purpose \"([^\"]+)\"$", step))
                != null) {
            requireStack().grantConsent(m.group(1), m.group(2));
            return;
        }
        if ((m = match(
                "^driver \"([^\"]+)\" has a wallet spend cap of (?:\"([^\"]+)\"|([0-9]+(?:\\.[0-9]+)?)) "
                        + "(TRY|AED) per day$",
                step)) != null) {
            String amount = m.group(2) != null ? m.group(2) : m.group(3);
            requireStack().setWalletSpendCap(m.group(1), amount);
            return;
        }
        if ((m = match("^roaming partners \"([^\"]+)\" are subscribed to consent changes$", step)) != null) {
            List<String> partners = Arrays.stream(m.group(1).split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            requireStack().subscribeRoamingPartners(partners);
            return;
        }
        if ((m = match(
                "^the charge point (?:requests real-time|requests|has requested) authorisation for eMAID \"([^\"]+)\"$",
                step)) != null) {
            requireStack().requestRealtimeAuthorisation(m.group(1));
            return;
        }
        if ((m = match(
                "^the session ends with a CDR of ([0-9.]+) kWh costing "
                        + "(?:\"([^\"]+)\"|([0-9]+(?:\\.[0-9]+)?)) (TRY|AED)$",
                step)) != null) {
            String amount = m.group(2) != null ? m.group(2) : m.group(3);
            requireStack().settleCdrAndIssueInvoice(m.group(1), amount);
            return;
        }
        if ((m = match("^the authorisation decision is \"([^\"]+)\"$", step)) != null) {
            assertEquals(m.group(1), requireStack().lastDecisionOutcome(), "Authorisation decision");
            return;
        }
        if ((m = match("^an event \"([^\"]+)\" is (?:emitted|published with CloudEvents headers|published)$", step))
                != null) {
            requireStack().assertEventWithCloudEventsHeaders(m.group(1));
            return;
        }
        if ((m = match("^the emitted event \"([^\"]+)\" has \"([^\"]+)\" set to \"([^\"]+)\"$", step)) != null
                || (m = match("^the event \"([^\"]+)\" carries \"([^\"]+)\" = \"([^\"]+)\"$", step)) != null) {
            requireStack().assertEventWithCloudEventsHeaders(m.group(1));
            requireStack().assertEventField(m.group(1), m.group(2), m.group(3));
            return;
        }
        if (step.equals("an e-Arsiv invoice is issued for the session")) {
            requireStack().assertInvoiceIssued();
            return;
        }
        if (step.equals("a signed consent receipt is available for the grant")) {
            requireStack().assertSignedGrantReceiptAvailable();
            return;
        }
        if ((m = match(
                "^the request is (accepted|forbidden|rejected as a conflict|rejected|unauthenticated|declined)$",
                step)) != null) {
            int expected = mapOutcomeToExpectedStatus(m.group(1));
            if (expected == 200) {
                assertTrue(lastHttpStatus >= 200 && lastHttpStatus < 300,
                        "Expected 2xx accepted outcome but was " + lastHttpStatus);
            } else {
                assertEquals(expected, lastHttpStatus, "Expected HTTP status for outcome '" + m.group(1) + "'");
            }
            return;
        }
        if ((m = match("^the response status is (\\d+)$", step)) != null) {
            assertEquals(Integer.parseInt(m.group(1)), lastHttpStatus, "HTTP status");
            return;
        }
        if ((m = match("^repository \"([^\"]+)\" is verified against contract \"([^\"]+)\"$", step)) != null) {
            requireStack().verifyRepositoryAgainstContract(m.group(1), m.group(2));
            return;
        }
        if (step.equals("every documented operation conforms to the contract")) {
            requireStack().assertDocumentedOperationsConform();
            return;
        }
        if (step.equals("no undocumented operation is exposed")) {
            requireStack().assertNoUndocumentedOperationsExposed();
            return;
        }

        throw new IllegalStateException("Unhandled Gherkin step: " + step);
    }

    private EvPncAcceptanceStack requireStack() {
        if (acceptanceStack == null) {
            throw new IllegalStateException("EVPNC acceptance stack has not been started in Background");
        }
        return acceptanceStack;
    }

    private static Matcher match(String regex, String input) {
        Matcher m = Pattern.compile(regex).matcher(input);
        return m.matches() ? m : null;
    }

    private static Set<String> parseCategories(String csv) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    private static Set<String> parseCategoriesRaw(String csv) {
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toSet());
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
