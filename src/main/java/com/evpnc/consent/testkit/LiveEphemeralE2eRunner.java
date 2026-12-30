package com.evpnc.consent.testkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * Executes CON-33 (TK-5) live conformance E2E scenarios against deployed {@code registry},
 * {@code decision}, Kafka, and {@code EV_PNC_simulator} hub mocks inside an ephemeral
 * Kubernetes staging namespace.
 */
public final class LiveEphemeralE2eRunner {

    private static final String GRANT_CHANGED_TOPIC = "ev.consent.grant-changed.v1";
    private static final Set<String> REQUIRED_CE_HEADERS =
            Set.of("ce_id", "ce_specversion", "ce_type", "ce_source", "traceparent", "mandateid");
    private static final Pattern TRACEPARENT_RE =
            Pattern.compile("^00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final EphemeralNamespaceConfig config;
    private final HttpClient httpClient;
    private final KafkaEventVerifier kafkaVerifier;

    public LiveEphemeralE2eRunner(EphemeralNamespaceConfig config) {
        this(config, new LiveKafkaEventVerifier(config.kafkaBootstrapServers(), config.requestTimeout()));
    }

    public LiveEphemeralE2eRunner(EphemeralNamespaceConfig config, KafkaEventVerifier kafkaVerifier) {
        if (config == null) {
            throw new IllegalArgumentException("config must not be null");
        }
        if (kafkaVerifier == null) {
            throw new IllegalArgumentException("kafkaVerifier must not be null");
        }
        this.config = config;
        this.kafkaVerifier = kafkaVerifier;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.requestTimeout())
                .build();
    }

    public E2eRunReport run() throws IOException, InterruptedException {
        long startNanos = System.nanoTime();

        // 1. Fail-closed readiness probes before mutating any state.
        probeReadiness("registry", config.registryUrl() + "/actuator/health/readiness");
        probeReadiness("decision", config.decisionUrl() + "/actuator/health/readiness");
        probeReadiness("simulator-hubject", config.simulatorHubjectUrl() + "/health");
        probeReadiness("simulator-gireve", config.simulatorGireveUrl() + "/health");

        // 2. Idempotent grant creation (201 Created on first run, 200 OK on replay).
        String grantPayload = buildGrantPayload();
        HttpResponse<String> grantResp = postJson(
                config.registryUrl() + "/v1/grants",
                config.idempotencyKey(),
                grantPayload);
        if (grantResp.statusCode() != 201 && grantResp.statusCode() != 200) {
            throw new IllegalStateException(
                    "Unexpected status from POST /v1/grants: " + grantResp.statusCode() + " body=" + grantResp.body());
        }
        boolean replayed = grantResp.statusCode() == 200;
        JsonNode grantJson = MAPPER.readTree(grantResp.body());
        String grantId = grantJson.path("grantId").asText("");
        String mandateId = grantJson.path("mandateId").asText("");
        if (grantId.isBlank()) {
            throw new IllegalStateException("Missing grantId in /v1/grants response");
        }

        // 3. Verify ISO/IEC TS 27560 ES256 signed receipt.
        HttpResponse<String> receiptResp = getJson(config.registryUrl() + "/v1/grants/" + grantId + "/receipt");
        if (receiptResp.statusCode() != 200 || !receiptResp.body().contains("ES256")) {
            throw new IllegalStateException(
                    "Expected 200 with ES256 receipt from registry, got " + receiptResp.statusCode());
        }

        // 4. Evaluate PDP decision before revocation (or confirm DENY on already-revoked replay).
        String initialDecision = evaluatePdp();
        if (!replayed && !"ALLOW".equals(initialDecision)) {
            throw new IllegalStateException("Expected initial PDP decision ALLOW, got " + initialDecision);
        }

        // 5. Revoke grant idempotently and verify Kafka CloudEvents + simulator hub propagation.
        String revokePayload = MAPPER.writeValueAsString(Map.of(
                "reason", "E2E_CONFORMANCE_REVOCATION",
                "namespace", config.namespace()));
        HttpResponse<String> revokeResp = postJson(
                config.registryUrl() + "/v1/grants/" + grantId + "/revoke",
                config.idempotencyKey() + "-revoke",
                revokePayload);
        if (revokeResp.statusCode() != 200) {
            throw new IllegalStateException(
                    "Expected 200 from POST /v1/grants/{id}/revoke, got " + revokeResp.statusCode());
        }

        boolean kafkaVerified = kafkaVerifier.verifyRevocationEvent(GRANT_CHANGED_TOPIC, grantId, mandateId);
        if (!kafkaVerified) {
            throw new IllegalStateException(
                    "Did not observe valid CloudEvents revocation on topic " + GRANT_CHANGED_TOPIC);
        }

        boolean simulatorNotified = notifySimulatorHubs(grantId, mandateId);
        if (!simulatorNotified) {
            throw new IllegalStateException("EV_PNC_simulator hub mocks did not acknowledge revocation");
        }

        // 6. Post-revocation PDP evaluation must fail closed with DENY.
        String postRevocationDecision = evaluatePdp();
        if (!"DENY".equals(postRevocationDecision)) {
            throw new IllegalStateException(
                    "Expected post-revocation PDP decision DENY, got " + postRevocationDecision);
        }

        long durationMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        return new E2eRunReport(
                config.namespace(),
                config.idempotencyKey(),
                grantId,
                initialDecision,
                postRevocationDecision,
                kafkaVerified,
                simulatorNotified,
                replayed,
                durationMs);
    }

    private void probeReadiness(String targetName, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(config.requestTimeout())
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IllegalStateException(
                    "Readiness probe failed for " + targetName + " at " + url + " with HTTP " + resp.statusCode());
        }
    }

    private String evaluatePdp() throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("driverRef", "drv-e2e-" + config.namespace());
        body.put("hubId", "hubject");
        body.put("purposeCode", "ROAMING_TOKEN_SYNC");
        body.put("requestedDataCategories", List.of("TOKEN_UID"));
        HttpResponse<String> resp = postJson(
                config.decisionUrl() + "/v1/decisions/evaluate",
                null,
                MAPPER.writeValueAsString(body));
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("Expected 200 from PDP /v1/decisions/evaluate, got " + resp.statusCode());
        }
        JsonNode json = MAPPER.readTree(resp.body());
        String outcome = json.path("outcome").asText("");
        if (outcome.isBlank()) {
            outcome = json.path("decision").asText("DENY");
        }
        return outcome;
    }

    private boolean notifySimulatorHubs(String grantId, String mandateId) throws IOException, InterruptedException {
        String payload = MAPPER.writeValueAsString(Map.of(
                "grantId", grantId,
                "mandateId", mandateId,
                "namespace", config.namespace(),
                "status", "REVOKED"));
        HttpResponse<String> hubjectResp = postJson(
                config.simulatorHubjectUrl() + "/api/oicp/consent/revocations",
                config.idempotencyKey() + "-hubject",
                payload);
        HttpResponse<String> gireveResp = postJson(
                config.simulatorGireveUrl() + "/ocpi/2.2.1/consent/revocations",
                config.idempotencyKey() + "-gireve",
                payload);
        return hubjectResp.statusCode() == 200 && gireveResp.statusCode() == 200;
    }

    private HttpResponse<String> getJson(String url) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(config.requestTimeout())
                .header("X-Tenant-Id", config.tenantId())
                .GET();
        if (!config.bearerToken().isBlank()) {
            builder.header("Authorization", "Bearer " + config.bearerToken());
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String url, String idempotencyKey, String jsonBody)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(config.requestTimeout())
                .header("Content-Type", "application/json")
                .header("X-Tenant-Id", config.tenantId())
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (!config.bearerToken().isBlank()) {
            builder.header("Authorization", "Bearer " + config.bearerToken());
        }
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String buildGrantPayload() throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("driverRef", "drv-e2e-" + config.namespace());
        payload.put("hubId", "hubject");
        payload.put("purposeCode", "ROAMING_TOKEN_SYNC");
        payload.put("dataCategories", List.of("TOKEN_UID"));
        payload.put("ttlSeconds", 3600);
        return MAPPER.writeValueAsString(payload);
    }

    /**
     * Pluggable verifier for Kafka CloudEvents revocation propagation.
     */
    @FunctionalInterface
    public interface KafkaEventVerifier {
        boolean verifyRevocationEvent(String topic, String grantId, String mandateId);
    }

    /**
     * Structured outcome of an ephemeral namespace E2E conformance run.
     */
    public record E2eRunReport(
            String namespace,
            String idempotencyKey,
            String grantId,
            String initialDecision,
            String postRevocationDecision,
            boolean kafkaEventVerified,
            boolean simulatorHubNotified,
            boolean replayed,
            long durationMs) {
    }

    private static final class LiveKafkaEventVerifier implements KafkaEventVerifier {

        private final String bootstrapServers;
        private final Duration timeout;

        private LiveKafkaEventVerifier(String bootstrapServers, Duration timeout) {
            this.bootstrapServers = bootstrapServers;
            this.timeout = timeout;
        }

        @Override
        public boolean verifyRevocationEvent(String topic, String grantId, String mandateId) {
            Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.GROUP_ID_CONFIG, "con-e2e-verifier-" + UUID.randomUUID());
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
                consumer.subscribe(List.of(topic));
                long deadline = System.currentTimeMillis() + timeout.toMillis();
                while (System.currentTimeMillis() < deadline) {
                    ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
                    for (ConsumerRecord<String, String> rec : records) {
                        if (matchesRevocationCloudEvent(rec, grantId, mandateId)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        private static boolean matchesRevocationCloudEvent(
                ConsumerRecord<String, String> rec,
                String expectedGrantId,
                String expectedMandateId) {
            String value = rec.value();
            if (value == null || !value.contains(expectedGrantId) || !value.contains("REVOKED")) {
                return false;
            }
            if (value.contains("email") || value.contains("tckn") || value.contains("phone")) {
                return false;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (Header h : rec.headers()) {
                if (h.value() != null) {
                    headers.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
                }
            }
            for (String required : REQUIRED_CE_HEADERS) {
                String v = headers.get(required);
                if (v == null || v.isBlank()) {
                    return false;
                }
            }
            String traceparent = headers.get("traceparent");
            if (!TRACEPARENT_RE.matcher(traceparent).matches()) {
                return false;
            }
            return expectedMandateId.isBlank() || expectedMandateId.equals(headers.get("mandateid"));
        }
    }
}
