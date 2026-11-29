package com.evpnc.consent.testkit;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Deterministic stateful conformance engine simulating all 31 {@code RC-*} EV PnC consent invariants.
 */
public class ConsentConformanceEngine {

    private static final String GENESIS_HASH = "0".repeat(64);
    private static final Set<String> PII_TOKENS = Set.of("vin", "plate", "tckn", "phone", "email", "iban");
    private static final Set<String> REQUIRED_CE_HEADERS = Set.of(
            "ce_id", "ce_specversion", "ce_type", "ce_source", "ce_time",
            "ce_subject", "traceparent", "correlationid", "dataclass", "tenant_id");

    private Instant now = Instant.parse("2026-11-30T10:00:00Z");
    private final Map<String, HubEntry> hubs = new HashMap<>();
    private final Map<String, Set<String>> purposes = new HashMap<>();
    private final Map<String, NoticeEntry> notices = new HashMap<>();
    private final Map<String, SafeguardEntry> safeguards = new HashMap<>();
    private final Map<String, GrantEntry> grantsByIdem = new HashMap<>();
    private final Map<String, GrantEntry> latestGrants = new HashMap<>();
    private final Map<String, DecisionEntry> cache = new HashMap<>();
    private final Map<String, PropagationEntry> propagations = new HashMap<>();
    private final Map<String, List<AuditEntry>> auditChains = new HashMap<>();
    private final Map<String, RightsEntry> rightsRequests = new HashMap<>();
    private final Map<String, String> principalRoles = new HashMap<>();
    private final List<EventEnvelope> outboxEvents = new ArrayList<>();
    private final KeyPair es256KeyPair;

    private String lastErrorCode;
    private GrantEntry lastGrant;
    private GrantEntry previousGrant;
    private ReceiptEntry lastReceipt;
    private DecisionEntry lastDecision;
    private boolean lastNoticeVerified;
    private double lastMeasuredP95Ms;
    private RightsEntry lastRightsRequest;

    public ConsentConformanceEngine() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            this.es256KeyPair = kpg.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to initialize ECDSA P-256 keypair", ex);
        }
    }

    public void registerHub(String tenantId, String hubId, String country, boolean active) {
        hubs.put(tenantKey(tenantId, hubId), new HubEntry(tenantId, hubId, country, active));
    }

    public void registerPurpose(String tenantId, String purposeCode, Set<String> categories) {
        purposes.put(tenantKey(tenantId, purposeCode), Set.copyOf(categories));
    }

    public void registerSafeguard(
            String tenantId,
            String hubId,
            String country,
            String mechanism,
            String status,
            Instant expiresAt) {
        safeguards.put(
                tenantKey(tenantId, hubId),
                new SafeguardEntry(UUID.randomUUID(), tenantId, hubId, country, mechanism, status, expiresAt));
        cache.keySet().removeIf(k -> k.startsWith(tenantId + "|") && k.contains("|" + hubId + "|"));
    }

    public void updateSafeguardStatus(String tenantId, String hubId, String newStatus) {
        SafeguardEntry existing = safeguards.get(tenantKey(tenantId, hubId));
        if (existing != null) {
            safeguards.put(tenantKey(tenantId, hubId), existing.withStatus(newStatus));
            cache.keySet().removeIf(k -> k.startsWith(tenantId + "|") && k.contains("|" + hubId + "|"));
        }
    }

    public SafeguardEntry getSafeguard(String tenantId, String hubId) {
        return safeguards.get(tenantKey(tenantId, hubId));
    }

    public void publishNotice(String tenantId, String noticeId, String purposeCode, String content) {
        notices.put(tenantKey(tenantId, noticeId), new NoticeEntry(noticeId, purposeCode, sha256(content)));
    }

    public void verifyNoticeDigest(String tenantId, String noticeId, String candidateText) {
        NoticeEntry entry = notices.get(tenantKey(tenantId, noticeId));
        lastNoticeVerified = entry != null && entry.contentHash().equals(sha256(candidateText));
    }

    public void registerPrincipal(String tenantId, String principalId, String role) {
        principalRoles.put(tenantKey(tenantId, principalId), role);
    }

    public void createGrant(
            String tenantId,
            String driverRef,
            String hubId,
            String purposeCode,
            Set<String> categories,
            long ttlSeconds,
            String idempotencyKey) {
        lastErrorCode = null;
        if (idempotencyKey != null) {
            GrantEntry replay = grantsByIdem.get(tenantKey(tenantId, idempotencyKey));
            if (replay != null) {
                previousGrant = lastGrant;
                lastGrant = replay;
                return;
            }
        }
        HubEntry hub = hubs.get(tenantKey(tenantId, hubId));
        if (hub == null || !hub.active()) {
            lastErrorCode = "HUB_INACTIVE";
            return;
        }
        Set<String> allowedCats = purposes.get(tenantKey(tenantId, purposeCode));
        if (allowedCats == null || !allowedCats.containsAll(categories)) {
            lastErrorCode = "CATEGORY_NOT_IN_PURPOSE";
            return;
        }

        UUID grantId = UUID.randomUUID();
        GrantEntry grant = new GrantEntry(
                grantId, tenantId, 1, driverRef, hubId, purposeCode,
                Set.copyOf(categories), "ACTIVE", now.plusSeconds(ttlSeconds), null);
        latestGrants.put(grantKey(tenantId, driverRef, hubId, purposeCode), grant);
        if (idempotencyKey != null) {
            grantsByIdem.put(tenantKey(tenantId, idempotencyKey), grant);
        }
        previousGrant = lastGrant;
        lastGrant = grant;
        lastReceipt = issueReceipt(grant);
        appendAudit(tenantId, "GRANT_CREATED", grantId.toString(), driverRef, "SUCCESS");
        emitEvent("ev.consent.grant-changed.v1", "RoamingGrantActive", tenantId, grantId, Map.of(
                "grantId", grantId.toString(),
                "driverRef", driverRef,
                "hubId", hubId,
                "version", 1));
    }

    public void attemptRevokeAsPrincipal(String tenantId, String actorId, String ownerDriverRef) {
        String role = principalRoles.getOrDefault(tenantKey(tenantId, actorId), "DRIVER");
        if ("DRIVER".equals(role) && !actorId.equals(ownerDriverRef)) {
            lastErrorCode = "FORBIDDEN_PRINCIPAL_SCOPE";
            return;
        }
        lastErrorCode = null;
    }

    public void revokeGrant(String tenantId, String driverRef, String hubId, String purposeCode, String reason) {
        String key = grantKey(tenantId, driverRef, hubId, purposeCode);
        GrantEntry current = latestGrants.get(key);
        if (current == null) {
            lastErrorCode = "GRANT_NOT_FOUND";
            return;
        }
        GrantEntry revoked = new GrantEntry(
                current.grantId(),
                current.tenantId(),
                current.version() + 1,
                current.driverRef(),
                current.hubId(),
                current.purposeCode(),
                current.categories(),
                "REVOKED",
                current.expiresAt(),
                now);
        latestGrants.put(key, revoked);
        lastGrant = revoked;
        cache.keySet().removeIf(k -> k.startsWith(tenantId + "|" + driverRef + "|" + hubId + "|"));
        propagations.put(
                key,
                new PropagationEntry(UUID.randomUUID(), revoked.grantId(), hubId, "PENDING",
                        0, now.plusSeconds(900), null));
        appendAudit(tenantId, "GRANT_REVOKED", revoked.grantId().toString(), driverRef, "SUCCESS");
        emitEvent("ev.consent.grant-changed.v1", "RoamingGrantRevoked", tenantId, revoked.grantId(), Map.of(
                "grantId", revoked.grantId().toString(),
                "driverRef", driverRef,
                "hubId", hubId,
                "reasonCode", reason,
                "version", revoked.version()));
    }

    public void replayStaleActiveProjection(
            String tenantId,
            String driverRef,
            String hubId,
            String purposeCode,
            long staleVersion) {
        String key = grantKey(tenantId, driverRef, hubId, purposeCode);
        GrantEntry current = latestGrants.get(key);
        if (current != null && staleVersion < current.version()) {
            return;
        }
        if (current != null && staleVersion == current.version() && "REVOKED".equals(current.status())) {
            return;
        }
    }

    public void simulateHubFailure(String tenantId, String driverRef, String hubId, String purposeCode, int times) {
        String key = grantKey(tenantId, driverRef, hubId, purposeCode);
        PropagationEntry entry = propagations.get(key);
        if (entry == null) {
            return;
        }
        int attempts = entry.attempts() + times;
        String status = attempts >= 3 ? "DEAD_LETTER" : "FAILED_RETRYABLE";
        propagations.put(key, new PropagationEntry(
                entry.taskId(), entry.grantId(), entry.hubId(), status, attempts, entry.dueAt(), null));
    }

    public void deliverAndAckPropagation(String tenantId, String driverRef, String hubId, String purposeCode) {
        String key = grantKey(tenantId, driverRef, hubId, purposeCode);
        PropagationEntry entry = propagations.get(key);
        if (entry == null) {
            return;
        }
        if (now.isAfter(entry.dueAt())) {
            lastErrorCode = "PROPAGATION_SLA_BREACHED";
            return;
        }
        propagations.put(key, new PropagationEntry(
                entry.taskId(), entry.grantId(), entry.hubId(), "DELIVERED",
                entry.attempts() + 1, entry.dueAt(), now));
    }

    public DecisionEntry evaluatePdp(
            String tenantId,
            String driverRef,
            String hubId,
            String purposeCode,
            Set<String> requestedCategories) {
        String cKey = tenantId + "|" + driverRef + "|" + hubId + "|" + purposeCode + "|" + requestedCategories;
        DecisionEntry cached = cache.get(cKey);
        if (cached != null && cached.expiresAt().isAfter(now)) {
            lastDecision = cached;
            return cached;
        }
        cache.remove(cKey);

        GrantEntry grant = latestGrants.get(grantKey(tenantId, driverRef, hubId, purposeCode));
        if (grant == null) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "NO_ACTIVE_GRANT");
        }
        if ("REVOKED".equals(grant.status())) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "GRANT_REVOKED");
        }
        if (!grant.expiresAt().isAfter(now)) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "GRANT_EXPIRED");
        }
        if (!grant.categories().containsAll(requestedCategories)) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "DATA_CATEGORY_NOT_CONSENTED");
        }
        SafeguardEntry safeguard = safeguards.get(tenantKey(tenantId, hubId));
        if (safeguard == null) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "NO_VALID_SAFEGUARD");
        }
        if ("SUSPENDED".equals(safeguard.status())) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "SAFEGUARD_SUSPENDED");
        }
        if ("REVOKED".equals(safeguard.status())) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "SAFEGUARD_REVOKED");
        }
        if (!"ACTIVE".equals(safeguard.status())
                || (safeguard.expiresAt() != null && !safeguard.expiresAt().isAfter(now))) {
            return recordDeny(tenantId, driverRef, hubId, purposeCode, "SAFEGUARD_EXPIRED");
        }

        long grantRem = Math.max(1L, Duration.between(now, grant.expiresAt()).toSeconds());
        long sfgRem = safeguard.expiresAt() == null
                ? 900L
                : Math.max(1L, Duration.between(now, safeguard.expiresAt()).toSeconds());
        int ttl = (int) Math.min(900L, Math.min(grantRem, sfgRem));
        DecisionEntry allow = new DecisionEntry(
                UUID.randomUUID(), "ALLOW", "GRANT_AND_SAFEGUARD_VALID", false, ttl, now.plusSeconds(ttl));
        cache.put(cKey, allow);
        lastDecision = allow;
        emitEvent("ev.consent.decision-logged.v1", "DecisionLogged", tenantId, allow.decisionId(), Map.of(
                "decisionId", allow.decisionId().toString(),
                "driverRef", driverRef,
                "hubId", hubId,
                "outcome", "ALLOW"));
        return allow;
    }

    public void benchmarkEvaluations(
            int count,
            String tenantId,
            String driverRef,
            String hubId,
            String purposeCode,
            Set<String> categories) {
        long[] nanos = new long[count];
        for (int i = 0; i < count; i++) {
            long start = System.nanoTime();
            evaluatePdp(tenantId, driverRef, hubId, purposeCode, categories);
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        int idx = (int) Math.ceil(0.95d * count) - 1;
        lastMeasuredP95Ms = nanos[idx] / 1_000_000.0d;
    }

    public void submitRightsRequest(String tenantId, String driverRef, String rightType) {
        UUID id = UUID.randomUUID();
        RightsEntry entry = new RightsEntry(
                id,
                tenantId,
                driverRef,
                rightType,
                "OPEN",
                now.plus(Duration.ofDays(7)),
                now.plus(Duration.ofDays(30)),
                now);
        rightsRequests.put(tenantKey(tenantId, driverRef), entry);
        lastRightsRequest = entry;
    }

    public void resolveRightsRequest(String tenantId, String driverRef) {
        RightsEntry entry = rightsRequests.get(tenantKey(tenantId, driverRef));
        if (entry == null) {
            return;
        }
        RightsEntry resolved = new RightsEntry(
                entry.requestId(), entry.tenantId(), entry.driverRef(), entry.rightType(),
                "RESOLVED", entry.targetDueAt(), entry.legalDueAt(), entry.createdAt());
        rightsRequests.put(tenantKey(tenantId, driverRef), resolved);
        lastRightsRequest = resolved;
        if ("ERASURE".equals(entry.rightType()) || "WITHDRAWAL".equals(entry.rightType())) {
            for (String key : new ArrayList<>(latestGrants.keySet())) {
                if (key.startsWith(tenantId + "|" + driverRef + "|")) {
                    GrantEntry g = latestGrants.get(key);
                    if ("ACTIVE".equals(g.status())) {
                        revokeGrant(tenantId, driverRef, g.hubId(), g.purposeCode(), "USER_WITHDREW_CONSENT");
                    }
                }
            }
        }
    }

    public List<RightsEntry> listRightsForTenant(String tenantId) {
        return rightsRequests.values().stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .toList();
    }

    public boolean allGrantsRevokedForDriver(String tenantId, String driverRef) {
        return latestGrants.entrySet().stream()
                .filter(e -> e.getKey().startsWith(tenantId + "|" + driverRef + "|"))
                .allMatch(e -> "REVOKED".equals(e.getValue().status()));
    }

    public void advanceClockSeconds(long seconds) {
        now = now.plusSeconds(seconds);
    }

    public boolean verifyAuditChain(String tenantId) {
        List<AuditEntry> chain = auditChains.getOrDefault(tenantId, List.of());
        if (chain.isEmpty()) {
            return false;
        }
        String expectedPrev = GENESIS_HASH;
        for (int i = 0; i < chain.size(); i++) {
            AuditEntry entry = chain.get(i);
            if (entry.sequenceNumber() != i + 1 || !expectedPrev.equals(entry.prevHash())) {
                return false;
            }
            if (Duration.between(entry.occurredAt(), entry.retentionUntil()).toDays() < 3650) {
                return false;
            }
            expectedPrev = entry.recordHash();
        }
        return true;
    }

    public boolean verifyOutboxCloudEventsAndNoPii() {
        if (outboxEvents.isEmpty()) {
            return false;
        }
        for (EventEnvelope event : outboxEvents) {
            if (!event.headers().keySet().containsAll(REQUIRED_CE_HEADERS)) {
                return false;
            }
            for (String payloadKey : event.payload().keySet()) {
                if (PII_TOKENS.contains(payloadKey.toLowerCase(Locale.ROOT))) {
                    return false;
                }
            }
        }
        return true;
    }

    public boolean verifyReceiptEs256Signature() {
        if (lastReceipt == null || !"ES256".equals(lastReceipt.alg())) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(es256KeyPair.getPublic());
            sig.update(lastReceipt.signingInput().getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.getUrlDecoder().decode(lastReceipt.signatureB64()));
        } catch (Exception ex) {
            return false;
        }
    }

    private DecisionEntry recordDeny(
            String tenantId,
            String driverRef,
            String hubId,
            String purposeCode,
            String reasonCode) {
        DecisionEntry deny = new DecisionEntry(UUID.randomUUID(), "DENY", reasonCode, true, 0, now);
        lastDecision = deny;
        emitEvent("ev.consent.decision-logged.v1", "DecisionLogged", tenantId, deny.decisionId(), Map.of(
                "decisionId", deny.decisionId().toString(),
                "driverRef", driverRef,
                "hubId", hubId,
                "purposeCode", purposeCode,
                "outcome", "DENY"));
        return deny;
    }

    private ReceiptEntry issueReceipt(GrantEntry grant) {
        try {
            String signingInput = grant.grantId() + "|" + grant.tenantId() + "|" + grant.version();
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(es256KeyPair.getPrivate());
            sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
            String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
            return new ReceiptEntry(UUID.randomUUID(), "ISO/IEC TS 27560:2023", "ES256", signingInput, encoded);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign receipt", ex);
        }
    }

    private void appendAudit(
            String tenantId,
            String eventType,
            String aggregateId,
            String subjectRef,
            String outcome) {
        List<AuditEntry> chain = auditChains.computeIfAbsent(tenantId, ignored -> new ArrayList<>());
        String prevHash = chain.isEmpty() ? GENESIS_HASH : chain.getLast().recordHash();
        long seq = chain.size() + 1L;
        String digest = sha256(tenantId + "|" + seq + "|" + eventType + "|" + aggregateId + "|" + prevHash);
        chain.add(new AuditEntry(
                seq, eventType, aggregateId, subjectRef, outcome, prevHash, digest,
                now, now.plus(Duration.ofDays(3650))));
    }

    private void emitEvent(
            String topic,
            String eventType,
            String tenantId,
            UUID subjectId,
            Map<String, Object> payload) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("ce_id", UUID.randomUUID().toString());
        headers.put("ce_specversion", "1.0");
        headers.put("ce_type", topic);
        headers.put("ce_source", "ev.consent.decision-logged.v1".equals(topic)
                ? "urn:evpnc:service:consent-decision"
                : "urn:evpnc:service:consent-registry");
        headers.put("ce_time", now.toString());
        headers.put("ce_subject", subjectId.toString());
        headers.put("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        headers.put("correlationid", "corr-testkit-0001");
        headers.put("dataclass", "pseudonymous");
        headers.put("tenant_id", tenantId);
        outboxEvents.add(new EventEnvelope(topic, eventType, headers, payload));
    }

    public String lastErrorCode() {
        return lastErrorCode;
    }

    public GrantEntry lastGrant() {
        return lastGrant;
    }

    public GrantEntry previousGrant() {
        return previousGrant;
    }

    public DecisionEntry lastDecision() {
        return lastDecision;
    }

    public boolean lastNoticeVerified() {
        return lastNoticeVerified;
    }

    public double lastMeasuredP95Ms() {
        return lastMeasuredP95Ms;
    }

    public RightsEntry lastRightsRequest() {
        return lastRightsRequest;
    }

    public PropagationEntry propagationFor(String tenantId, String driverRef, String hubId, String purposeCode) {
        return propagations.get(grantKey(tenantId, driverRef, hubId, purposeCode));
    }

    public boolean hasOutboxEvent(String topic, String eventType) {
        return outboxEvents.stream().anyMatch(e -> e.topic().equals(topic) && e.eventType().equals(eventType));
    }

    private static String tenantKey(String tenantId, String id) {
        return tenantId + "|" + id;
    }

    private static String grantKey(String tenantId, String driverRef, String hubId, String purposeCode) {
        return tenantId + "|" + driverRef + "|" + hubId + "|" + purposeCode;
    }

    private static String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] bytes = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record HubEntry(String tenantId, String hubId, String country, boolean active) {
    }

    public record NoticeEntry(String noticeId, String purposeCode, String contentHash) {
    }

    public record SafeguardEntry(
            UUID safeguardId,
            String tenantId,
            String hubId,
            String country,
            String mechanism,
            String status,
            Instant expiresAt) {
        public SafeguardEntry withStatus(String nextStatus) {
            return new SafeguardEntry(safeguardId, tenantId, hubId, country, mechanism, nextStatus, expiresAt);
        }
    }

    public record GrantEntry(
            UUID grantId,
            String tenantId,
            long version,
            String driverRef,
            String hubId,
            String purposeCode,
            Set<String> categories,
            String status,
            Instant expiresAt,
            Instant revokedAt) {
    }

    public record ReceiptEntry(
            UUID receiptId,
            String schemaVersion,
            String alg,
            String signingInput,
            String signatureB64) {
    }

    public record DecisionEntry(
            UUID decisionId,
            String outcome,
            String reasonCode,
            boolean failClosed,
            int ttlSeconds,
            Instant expiresAt) {
    }

    public record PropagationEntry(
            UUID taskId,
            UUID grantId,
            String hubId,
            String status,
            int attempts,
            Instant dueAt,
            Instant deliveredAt) {
    }

    public record AuditEntry(
            long sequenceNumber,
            String eventType,
            String aggregateId,
            String subjectRef,
            String outcome,
            String prevHash,
            String recordHash,
            Instant occurredAt,
            Instant retentionUntil) {
    }

    public record RightsEntry(
            UUID requestId,
            String tenantId,
            String driverRef,
            String rightType,
            String status,
            Instant targetDueAt,
            Instant legalDueAt,
            Instant createdAt) {
    }

    public record EventEnvelope(
            String topic,
            String eventType,
            Map<String, String> headers,
            Map<String, Object> payload) {
    }
}
