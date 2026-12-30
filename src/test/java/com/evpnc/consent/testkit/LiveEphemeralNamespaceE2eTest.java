package com.evpnc.consent.testkit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * CON-33 (TK-5): Verifies live ephemeral Kubernetes staging namespace E2E configuration,
 * fail-closed validation, end-to-end execution against registry, decision, Kafka, and
 * EV_PNC_simulator hub mocks, idempotent replay, K8s Job manifest, and CI workflow hygiene.
 */
class LiveEphemeralNamespaceE2eTest {

    private static final String KAFKA_IMAGE =
            "apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837";
    private static final Pattern USES_PATTERN = Pattern.compile("uses:\\s+([^\\s#]+)");
    private static final Pattern SHA_PIN_PATTERN = Pattern.compile("^[^@]+@[0-9a-f]{40}$");

    @Test
    void featureFileDefinesHappyNegativeAndIdempotencyScenarios() throws Exception {
        Path featurePath = Path.of("features/backlog/con_33.feature");
        assertThat(Files.isRegularFile(featurePath)).isTrue();
        FeatureParser.FeatureDocument doc = FeatureParser.parse(featurePath);
        assertThat(doc.featureTags()).contains("CON-33", "kaneo-backlog", "TK-5");
        assertThat(doc.scenarios()).hasSize(3);
        assertThat(doc.scenarios().stream().flatMap(s -> s.tags().stream()).toList())
                .contains("happy", "negative", "idempotency");
    }

    @Test
    void invalidOrNonEphemeralConfigFailsClosed() {
        Map<String, String> prodEnv = validEnvMap("http://127.0.0.1:8081", "http://127.0.0.1:8082",
                "127.0.0.1:9092", "http://127.0.0.1:8083", "http://127.0.0.1:8084");
        prodEnv.put("E2E_K8S_NAMESPACE", "production");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(prodEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ephemeral");

        Map<String, String> defaultEnv = new LinkedHashMap<>(prodEnv);
        defaultEnv.put("E2E_K8S_NAMESPACE", "default");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(defaultEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ephemeral");

        Map<String, String> badUrlEnv = validEnvMap("ftp://invalid", "http://127.0.0.1:8082",
                "127.0.0.1:9092", "http://127.0.0.1:8083", "http://127.0.0.1:8084");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(badUrlEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("E2E_REGISTRY_URL");

        Map<String, String> badKafkaEnv = validEnvMap("http://127.0.0.1:8081", "http://127.0.0.1:8082",
                "missing-port", "http://127.0.0.1:8083", "http://127.0.0.1:8084");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(badKafkaEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("E2E_KAFKA_BOOTSTRAP_SERVERS");

        Map<String, String> missingSimEnv = validEnvMap("http://127.0.0.1:8081", "http://127.0.0.1:8082",
                "127.0.0.1:9092", "", "http://127.0.0.1:8084");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(missingSimEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("E2E_SIMULATOR_HUBJECT_URL");

        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(null))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, String> badTimeoutEnv = validEnvMap("http://127.0.0.1:8081", "http://127.0.0.1:8082",
                "127.0.0.1:9092", "http://127.0.0.1:8083", "http://127.0.0.1:8084");
        badTimeoutEnv.put("E2E_REQUEST_TIMEOUT_SECONDS", "999");
        assertThatThrownBy(() -> EphemeralNamespaceConfig.fromEnv(badTimeoutEnv))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("E2E_REQUEST_TIMEOUT_SECONDS");

        Map<String, String> okTimeoutEnv = validEnvMap("http://127.0.0.1:8081/", "http://127.0.0.1:8082/",
                "127.0.0.1:9092", "http://127.0.0.1:8083/", "http://127.0.0.1:8084/");
        okTimeoutEnv.put("E2E_REQUEST_TIMEOUT_SECONDS", "15");
        EphemeralNamespaceConfig parsed = EphemeralNamespaceConfig.fromEnv(okTimeoutEnv);
        assertThat(parsed.registryUrl()).isEqualTo("http://127.0.0.1:8081");
        assertThat(parsed.requestTimeout()).isEqualTo(Duration.ofSeconds(15));
    }

    @Test
    void missingKafkaEventOrSimulatorFailureFailsClosed() {
        WireMockServer registry = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        WireMockServer decision = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        WireMockServer simulator = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        registry.start();
        decision.start();
        simulator.start();
        try {
            stubHealthyTargets(registry, decision, simulator, simulator);
            registry.stubFor(post(urlEqualTo("/v1/grants"))
                    .willReturn(aResponse().withStatus(201)
                            .withBody("{\"grantId\":\"grt-fail-1\",\"mandateId\":\"mnd-fail-1\"}")));
            registry.stubFor(get(urlEqualTo("/v1/grants/grt-fail-1/receipt"))
                    .willReturn(aResponse().withStatus(200)
                            .withBody("{\"jws\":{\"alg\":\"ES256\"}}")));
            registry.stubFor(post(urlEqualTo("/v1/grants/grt-fail-1/revoke"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"REVOKED\"}")));
            decision.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"outcome\":\"ALLOW\"}")));

            EphemeralNamespaceConfig cfg = EphemeralNamespaceConfig.fromEnv(validEnvMap(
                    "http://127.0.0.1:" + registry.port(),
                    "http://127.0.0.1:" + decision.port(),
                    "127.0.0.1:9092",
                    "http://127.0.0.1:" + simulator.port(),
                    "http://127.0.0.1:" + simulator.port()));

            LiveEphemeralE2eRunner missingKafka = new LiveEphemeralE2eRunner(cfg, (t, g, m) -> false);
            assertThatThrownBy(missingKafka::run)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("CloudEvents revocation");

            simulator.stubFor(post(urlEqualTo("/api/oicp/consent/revocations"))
                    .willReturn(aResponse().withStatus(500)));
            simulator.stubFor(post(urlEqualTo("/ocpi/2.2.1/consent/revocations"))
                    .willReturn(aResponse().withStatus(200)));
            LiveEphemeralE2eRunner simFail = new LiveEphemeralE2eRunner(cfg, (t, g, m) -> true);
            assertThatThrownBy(simFail::run)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("EV_PNC_simulator");
        } finally {
            registry.stop();
            decision.stop();
            simulator.stop();
        }
    }

    @Test
    void unhealthyServiceFailsClosedWithZeroStateWritten() {
        WireMockServer registry = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        WireMockServer decision = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        WireMockServer simulator = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        registry.start();
        decision.start();
        simulator.start();
        try {
            registry.stubFor(get(urlEqualTo("/actuator/health/readiness"))
                    .willReturn(aResponse().withStatus(503).withBody("{\"status\":\"DOWN\"}")));
            decision.stubFor(get(urlEqualTo("/actuator/health/readiness"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));
            simulator.stubFor(get(urlEqualTo("/health"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));

            EphemeralNamespaceConfig cfg = EphemeralNamespaceConfig.fromEnv(validEnvMap(
                    "http://127.0.0.1:" + registry.port(),
                    "http://127.0.0.1:" + decision.port(),
                    "127.0.0.1:9092",
                    "http://127.0.0.1:" + simulator.port(),
                    "http://127.0.0.1:" + simulator.port()));

            LiveEphemeralE2eRunner runner = new LiveEphemeralE2eRunner(cfg, (topic, grantId, mandateId) -> true);
            assertThatThrownBy(runner::run)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Readiness probe failed");

            registry.verify(0, postRequestedFor(urlEqualTo("/v1/grants")));
            decision.verify(0, postRequestedFor(urlEqualTo("/v1/decisions/evaluate")));
        } finally {
            registry.stop();
            decision.stop();
            simulator.stop();
        }
    }

    @Test
    void happyPathAndIdempotentReplayExecuteAgainstDeployedTargetsAndRealKafka() throws Exception {
        try (KafkaContainer kafka = new KafkaContainer(
                DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("apache/kafka"))) {
            kafka.start();

            WireMockServer registry = new WireMockServer(WireMockConfiguration.options().dynamicPort());
            WireMockServer decision = new WireMockServer(WireMockConfiguration.options().dynamicPort());
            WireMockServer hubjectSim = new WireMockServer(WireMockConfiguration.options().dynamicPort());
            WireMockServer gireveSim = new WireMockServer(WireMockConfiguration.options().dynamicPort());
            registry.start();
            decision.start();
            hubjectSim.start();
            gireveSim.start();

            try {
                String grantId = "grt-e2e-con33-01";
                String mandateId = "mnd-e2e-con33-01";
                String idempotencyKey = "idem-con33-run-1";
                AtomicBoolean revoked = new AtomicBoolean(false);
                AtomicInteger grantCreateCount = new AtomicInteger(0);

                stubHealthyTargets(registry, decision, hubjectSim, gireveSim);
                stubGrantLifecycle(registry, decision, hubjectSim, gireveSim,
                        grantId, mandateId, idempotencyKey, revoked, grantCreateCount, kafka.getBootstrapServers());

                Map<String, String> env = validEnvMap(
                        "http://127.0.0.1:" + registry.port(),
                        "http://127.0.0.1:" + decision.port(),
                        kafka.getBootstrapServers(),
                        "http://127.0.0.1:" + hubjectSim.port(),
                        "http://127.0.0.1:" + gireveSim.port());
                env.put("E2E_IDEMPOTENCY_KEY", idempotencyKey);
                env.put("E2E_BEARER_TOKEN", "test.jwt.token");

                EphemeralNamespaceConfig cfg = EphemeralNamespaceConfig.fromEnv(env);
                LiveEphemeralE2eRunner runner = new LiveEphemeralE2eRunner(cfg);

                // First run (happy path)
                LiveEphemeralE2eRunner.E2eRunReport first = runner.run();
                assertThat(first.namespace()).isEqualTo("con-e2e-staging-01");
                assertThat(first.grantId()).isEqualTo(grantId);
                assertThat(first.initialDecision()).isEqualTo("ALLOW");
                assertThat(first.postRevocationDecision()).isEqualTo("DENY");
                assertThat(first.kafkaEventVerified()).isTrue();
                assertThat(first.simulatorHubNotified()).isTrue();
                assertThat(first.replayed()).isFalse();

                // Second run with same idempotency key (idempotency path)
                LiveEphemeralE2eRunner.E2eRunReport replay = runner.run();
                assertThat(replay.grantId()).isEqualTo(grantId);
                assertThat(replay.replayed()).isTrue();
                assertThat(replay.postRevocationDecision()).isEqualTo("DENY");
                assertThat(grantCreateCount.get()).isEqualTo(1);
            } finally {
                registry.stop();
                decision.stop();
                hubjectSim.stop();
                gireveSim.stop();
            }
        }
    }

    @Test
    void k8sJobManifestAndEphemeralWorkflowEnforceSecurityAndPinning() throws Exception {
        Path jobPath = Path.of("k8s/ephemeral-e2e-job.yaml");
        assertThat(Files.isRegularFile(jobPath)).isTrue();
        String jobYaml = Files.readString(jobPath, StandardCharsets.UTF_8);
        assertThat(jobYaml).contains("kind: Job");
        assertThat(jobYaml).contains("runAsNonRoot: true");
        assertThat(jobYaml).contains("readOnlyRootFilesystem: true");
        assertThat(jobYaml).contains("ttlSecondsAfterFinished:");
        assertThat(jobYaml).contains("E2E_K8S_NAMESPACE");
        assertThat(jobYaml).contains("E2E_REGISTRY_URL");
        assertThat(jobYaml).contains("E2E_DECISION_URL");
        assertThat(jobYaml).contains("E2E_KAFKA_BOOTSTRAP_SERVERS");
        assertThat(jobYaml).contains("E2E_SIMULATOR_HUBJECT_URL");
        assertThat(jobYaml).doesNotContain(":latest");

        Path wfPath = Path.of(".github/workflows/ephemeral-k8s-e2e.yml");
        assertThat(Files.isRegularFile(wfPath)).isTrue();
        String wfYaml = Files.readString(wfPath, StandardCharsets.UTF_8);
        assertThat(wfYaml).contains("workflow_dispatch:");
        assertThat(wfYaml).contains("vars.CI_RUNNER_LABELS");
        assertThat(wfYaml).contains("java-version: \"25\"");
        assertThat(wfYaml).contains("LiveEphemeralNamespaceE2eTest");
        assertThat(wfYaml).contains("kubectl delete namespace");
        assertThat(wfYaml).doesNotContain("runs-on: ubuntu-latest");
        assertThat(wfYaml).doesNotContain(":latest");
        assertThat(wfYaml).doesNotContain("python3");

        Matcher matcher = USES_PATTERN.matcher(wfYaml);
        int count = 0;
        while (matcher.find()) {
            count++;
            String ref = matcher.group(1);
            assertThat(SHA_PIN_PATTERN.matcher(ref).matches())
                    .as("Action reference must pin full 40-char commit SHA: %s", ref)
                    .isTrue();
        }
        assertThat(count).isGreaterThanOrEqualTo(3);
    }

    private static Map<String, String> validEnvMap(
            String registryUrl,
            String decisionUrl,
            String kafkaBootstrap,
            String hubjectUrl,
            String gireveUrl) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("E2E_K8S_NAMESPACE", "con-e2e-staging-01");
        env.put("E2E_REGISTRY_URL", registryUrl);
        env.put("E2E_DECISION_URL", decisionUrl);
        env.put("E2E_KAFKA_BOOTSTRAP_SERVERS", kafkaBootstrap);
        env.put("E2E_SIMULATOR_HUBJECT_URL", hubjectUrl);
        env.put("E2E_SIMULATOR_GIREVE_URL", gireveUrl);
        env.put("E2E_TENANT_ID", "tr-evpnc-emsp-01");
        return env;
    }

    private static void stubHealthyTargets(
            WireMockServer registry,
            WireMockServer decision,
            WireMockServer hubjectSim,
            WireMockServer gireveSim) {
        registry.stubFor(get(urlEqualTo("/actuator/health/readiness"))
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));
        decision.stubFor(get(urlEqualTo("/actuator/health/readiness"))
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));
        hubjectSim.stubFor(get(urlEqualTo("/health"))
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));
        gireveSim.stubFor(get(urlEqualTo("/health"))
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"UP\"}")));
    }

    private static void stubGrantLifecycle(
            WireMockServer registry,
            WireMockServer decision,
            WireMockServer hubjectSim,
            WireMockServer gireveSim,
            String grantId,
            String mandateId,
            String idempotencyKey,
            AtomicBoolean revoked,
            AtomicInteger grantCreateCount,
            String kafkaBootstrap) {
        // First POST /v1/grants returns 201 Created; second with same Idempotency-Key returns 200 OK replay
        registry.stubFor(post(urlEqualTo("/v1/grants"))
                .inScenario("con33-idem")
                .whenScenarioStateIs("Started")
                .withHeader("Idempotency-Key", equalTo(idempotencyKey))
                .willSetStateTo("Created")
                .willReturn(aResponse().withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"grantId\":\"" + grantId + "\",\"mandateId\":\""
                                + mandateId + "\",\"status\":\"ACTIVE\",\"version\":1}")));

        registry.stubFor(post(urlEqualTo("/v1/grants"))
                .inScenario("con33-idem")
                .whenScenarioStateIs("Created")
                .withHeader("Idempotency-Key", equalTo(idempotencyKey))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"grantId\":\"" + grantId + "\",\"mandateId\":\""
                                + mandateId + "\",\"status\":\"REVOKED\",\"version\":2}")));

        registry.addMockServiceRequestListener((req, resp) -> {
            if ("POST".equals(req.getMethod().getName()) && "/v1/grants".equals(req.getUrl())
                    && resp.getStatus() == 201) {
                grantCreateCount.incrementAndGet();
            }
            if ("POST".equals(req.getMethod().getName())
                    && ("/v1/grants/" + grantId + "/revoke").equals(req.getUrl())) {
                revoked.set(true);
                publishRevocationCloudEvent(kafkaBootstrap, grantId, mandateId);
            }
        });

        registry.stubFor(get(urlEqualTo("/v1/grants/" + grantId + "/receipt"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"schema\":\"ISO/IEC TS 27560\",\"grantId\":\"" + grantId
                                + "\",\"jws\":{\"alg\":\"ES256\",\"signature\":\"es256-sig-ok\"}}")));

        registry.stubFor(post(urlEqualTo("/v1/grants/" + grantId + "/revoke"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"grantId\":\"" + grantId + "\",\"status\":\"REVOKED\",\"version\":2}")));

        decision.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                .inScenario("pdp-state")
                .whenScenarioStateIs("Started")
                .willSetStateTo("Revoked")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"outcome\":\"ALLOW\",\"reasonCode\":\"GRANT_AND_SAFEGUARD_VALID\","
                                + "\"failClosed\":false,\"ttlSeconds\":300}")));

        decision.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                .inScenario("pdp-state")
                .whenScenarioStateIs("Revoked")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"outcome\":\"DENY\",\"reasonCode\":\"GRANT_REVOKED\","
                                + "\"failClosed\":true,\"ttlSeconds\":0}")));

        hubjectSim.stubFor(post(urlEqualTo("/api/oicp/consent/revocations"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ACKNOWLEDGED\",\"hub\":\"hubject\"}")));

        gireveSim.stubFor(post(urlEqualTo("/ocpi/2.2.1/consent/revocations"))
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ACKNOWLEDGED\",\"hub\":\"gireve\"}")));
    }

    private static void publishRevocationCloudEvent(String bootstrapServers, String grantId, String mandateId) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            String payload = "{\"grantId\":\"" + grantId + "\",\"mandateId\":\"" + mandateId
                    + "\",\"status\":\"REVOKED\",\"version\":2}";
            ProducerRecord<String, String> record =
                    new ProducerRecord<>("ev.consent.grant-changed.v1", grantId, payload);
            record.headers().add(new RecordHeader("ce_id", ("ce-" + grantId).getBytes(StandardCharsets.UTF_8)));
            record.headers().add(new RecordHeader("ce_specversion", "1.0".getBytes(StandardCharsets.UTF_8)));
            record.headers().add(new RecordHeader("ce_type",
                    "ev.consent.grant-changed.v1".getBytes(StandardCharsets.UTF_8)));
            record.headers().add(new RecordHeader("ce_source",
                    "/ev-pnc/consent-registry".getBytes(StandardCharsets.UTF_8)));
            record.headers().add(new RecordHeader("traceparent",
                    "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01".getBytes(StandardCharsets.UTF_8)));
            record.headers().add(new RecordHeader("mandateid", mandateId.getBytes(StandardCharsets.UTF_8)));
            producer.send(record).get(Duration.ofSeconds(10).toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to publish test revocation event", ex);
        }
    }
}
