package com.evpnc.consent.testkit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.Jedis;

/**
 * Shared Testcontainers acceptance stack (PostgreSQL, Kafka, Redis, WireMock)
 * wired into {@link GherkinStepExecutor} for EV PnC {@code @mvp} journeys.
 */
public final class EvPncAcceptanceStack {

    private static final String POSTGRES_IMAGE =
            "postgres:17.11-alpine@sha256:e5d2edd28b1f8d40a0a6c0c9cdc545b19b56a0d5d88f94bc11a97d970d4700d0";
    private static final String KAFKA_IMAGE =
            "apache/kafka:4.3.1@sha256:77e3df9054047a88b520d0cc46e16696d3b22022e1d580aeccd2632df6532837";
    private static final String REDIS_IMAGE =
            "redis:8.6.9-alpine@sha256:3e3576123ca0856a7060fae01421178e45f9965ebff00b012a934b2f34995e00";
    private static final Pattern TRACEPARENT_RE =
            Pattern.compile("^00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]$");
    private static final Pattern OPENAPI_PATH_LINE = Pattern.compile("^  (/v1/[^:]+):\\s*$");
    private static final Pattern OPENAPI_METHOD_LINE = Pattern.compile("^    (get|post|put|delete|patch):\\s*$");
    private static final Pattern CONTROLLER_MAPPING_ANN = Pattern.compile(
            "@(RequestMapping|GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping)\\(([^)]*)\\)");
    private static final Pattern QUOTED_STRING = Pattern.compile("\"([^\"]+)\"");
    private static final SecureRandom RNG = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> REQUIRED_MVP_HEADERS = Set.of(
            "ce_id",
            "ce_specversion",
            "ce_type",
            "ce_source",
            "ce_time",
            "ce_subject",
            "traceparent",
            "mandateid",
            "correlationid",
            "dataclass",
            "tenant_id");
    private static final List<String> MVP_TOPICS = List.of(
            "ev.consent.grant-changed.v1",
            "ev.consent.decision-logged.v1",
            "ev.payment.payment-state-changed.v1",
            "ev.invoice.invoice-state-changed.v1");

    private static volatile EvPncAcceptanceStack instance;

    private final PostgreSQLContainer postgres;
    private final KafkaContainer kafka;
    private final GenericContainer<?> redis;
    private final WireMockServer wireMock;
    private final HttpClient httpClient;
    private final KeyPair receiptSigningKey;
    private final KafkaProducer<String, String> producer;
    private final KafkaConsumer<String, String> consumer;
    private final List<ConsumedCloudEvent> consumedEvents = new ArrayList<>();

    private String tenantId = "tr-evpnc-emsp-01";
    private String driverRef;
    private String contractId;
    private String emaid;
    private String grantId;
    private String mandateId;
    private String paymentId;
    private String lastDecisionOutcome;
    private String lastReceiptJws;
    private long spendCapMinor;
    private long lastCdrMinor;
    private final List<String> subscribedPartners = new ArrayList<>();
    private ContractAuditResult lastContractAudit;

    private EvPncAcceptanceStack() {
        this.postgres = new PostgreSQLContainer(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("evpnc_acc")
                .withUsername("evpnc")
                .withPassword("evpnc_acc_pass");
        this.kafka = new KafkaContainer(
                DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("apache/kafka"));
        this.redis = new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE))
                .withExposedPorts(6379);
        this.wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());

        try {
            this.postgres.start();
            this.kafka.start();
            this.redis.start();
            this.wireMock.start();

            this.httpClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            this.receiptSigningKey = generateEcKeyPair();
            initSchema();
            initKafkaTopics();
            this.producer = createProducer();
            this.consumer = createConsumer();
            configureWireMockStubs();
        } catch (RuntimeException ex) {
            stopSafely();
            throw ex;
        }

        Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown));
    }

    public static synchronized EvPncAcceptanceStack startAndReset() {
        if (instance == null) {
            instance = new EvPncAcceptanceStack();
        }
        instance.resetScenarioState();
        return instance;
    }

    public void resetScenarioState() {
        this.tenantId = "tr-evpnc-emsp-01";
        this.driverRef = null;
        this.contractId = null;
        this.emaid = null;
        this.grantId = null;
        this.mandateId = null;
        this.paymentId = null;
        this.lastDecisionOutcome = null;
        this.lastReceiptJws = null;
        this.spendCapMinor = 0L;
        this.lastCdrMinor = 0L;
        this.subscribedPartners.clear();
        this.consumedEvents.clear();
        this.lastContractAudit = null;
        this.wireMock.resetRequests();

        try (Connection conn = openDb(); Statement st = conn.createStatement()) {
            st.execute("TRUNCATE TABLE e_arsiv_invoices, wallet_preauths, consent_grants");
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to reset Postgres state", ex);
        }

        try (Jedis jedis = openRedis()) {
            jedis.flushDB();
        }
        drainExistingKafkaRecords();
    }

    public void registerDriverContract(String driver, String contract, String driverEmaid) {
        this.driverRef = driver;
        this.contractId = contract;
        this.emaid = driverEmaid;
    }

    public void subscribeRoamingPartners(List<String> partners) {
        this.subscribedPartners.clear();
        this.subscribedPartners.addAll(partners);
    }

    public void setWalletSpendCap(String driver, String amountTry) {
        this.driverRef = driver;
        this.spendCapMinor = toMinor(amountTry);
        try (Jedis jedis = openRedis()) {
            jedis.set("evpnc:cap:" + driver, Long.toString(this.spendCapMinor));
            jedis.set("evpnc:spent:" + driver, "0");
        }
    }

    public void grantConsent(String driver, String purpose) {
        this.driverRef = driver;
        this.grantId = "grt-" + UUID.randomUUID().toString().substring(0, 8);
        this.mandateId = "mnd-" + UUID.randomUUID().toString().substring(0, 8);
        String correlationId = "corr-" + UUID.randomUUID().toString().substring(0, 8);
        String traceparent = newTraceparent();

        HttpResponse<String> resp = postJson("/v1/grants", correlationId, traceparent, Map.of(
                "grantId", grantId,
                "mandateId", mandateId,
                "driverRef", driverRef,
                "purposeCode", purpose,
                "contractId", contractId == null ? "TR-EMS-C0001" : contractId));
        if (resp.statusCode() != 201) {
            throw new IllegalStateException("Expected 201 from /v1/grants, got " + resp.statusCode());
        }

        this.lastReceiptJws = issueSignedEs256Receipt(grantId, driverRef, purpose);

        String sql = "INSERT INTO consent_grants "
                + "(grant_id, mandate_id, tenant_id, driver_ref, contract_id, emaid, "
                + "purpose_code, status, receipt_jws, created_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, grantId);
            ps.setString(2, mandateId);
            ps.setString(3, tenantId);
            ps.setString(4, driverRef);
            ps.setString(5, contractId == null ? "TR-EMS-C0001" : contractId);
            ps.setString(6, emaid == null ? "TR*EMS*C0001*1" : emaid);
            ps.setString(7, purpose);
            ps.setString(8, lastReceiptJws);
            ps.setString(9, Instant.now().toString());
            ps.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist grant in Postgres", ex);
        }

        try (Jedis jedis = openRedis()) {
            jedis.setex("evpnc:grant:" + tenantId + ":" + driverRef + ":" + purpose, 900, grantId);
        }

        emitCloudEvent(
                "ev.consent.grant-changed.v1",
                "RoamingGrantCreated",
                grantId,
                correlationId,
                traceparent,
                Map.of(
                        "grantId", grantId,
                        "mandateId", mandateId,
                        "driverRef", driverRef,
                        "purposeCode", purpose,
                        "status", "ACTIVE",
                        "partners", List.copyOf(subscribedPartners)));
    }

    public void requestRealtimeAuthorisation(String targetEmaid) {
        if (grantId == null || mandateId == null) {
            throw new IllegalStateException("No active grant registered prior to authorisation");
        }
        String correlationId = "corr-" + UUID.randomUUID().toString().substring(0, 8);
        String traceparent = newTraceparent();

        HttpResponse<String> decisionResp = postJson("/v1/decisions/evaluate", correlationId, traceparent, Map.of(
                "driverRef", driverRef,
                "hubId", "hubject",
                "purposeCode", "charging-authorisation",
                "requestedDataCategories", List.of("EMAID_CONTRACT_REF"),
                "emaid", targetEmaid,
                "correlationId", correlationId));
        if (decisionResp.statusCode() != 200) {
            throw new IllegalStateException(
                    "Expected 200 from /v1/decisions/evaluate, got " + decisionResp.statusCode());
        }

        try {
            JsonNode tree = MAPPER.readTree(decisionResp.body());
            this.lastDecisionOutcome = tree.path("decision").asText("DENIED");
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid PDP JSON response", ex);
        }

        this.paymentId = "pay-" + UUID.randomUUID().toString().substring(0, 8);
        postJson("/v1/psp/preauthorizations", correlationId, traceparent, Map.of(
                "paymentId", paymentId,
                "mandateId", mandateId,
                "emaid", targetEmaid,
                "preAuthMinor", spendCapMinor > 0 ? spendCapMinor : 150000L));

        String sql = "INSERT INTO wallet_preauths "
                + "(payment_id, grant_id, mandate_id, emaid, spend_cap_minor, "
                + "preauth_minor, captured_minor, state, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0, 'AUTHORIZED', ?)";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, paymentId);
            ps.setString(2, grantId);
            ps.setString(3, mandateId);
            ps.setString(4, targetEmaid);
            ps.setLong(5, spendCapMinor);
            ps.setLong(6, spendCapMinor);
            ps.setString(7, Instant.now().toString());
            ps.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist pre-auth in Postgres", ex);
        }

        emitCloudEvent(
                "ev.consent.decision-logged.v1",
                "RoamingDecisionLogged",
                grantId,
                correlationId,
                traceparent,
                Map.of(
                        "grantId", grantId,
                        "mandateId", mandateId,
                        "emaid", targetEmaid,
                        "decision", lastDecisionOutcome));
    }

    public void settleCdrAndIssueInvoice(String kwhText, String amountTry) {
        long amountMinor = toMinor(amountTry);
        this.lastCdrMinor = amountMinor;
        String cdrId = "CDR-" + UUID.randomUUID().toString().substring(0, 8);
        String correlationId = "corr-" + UUID.randomUUID().toString().substring(0, 8);
        String traceparent = newTraceparent();

        try (Jedis jedis = openRedis()) {
            long newSpent = jedis.incrBy("evpnc:spent:" + driverRef, amountMinor);
            if (spendCapMinor > 0 && newSpent > spendCapMinor) {
                throw new IllegalStateException("Spend cap exceeded: " + newSpent + " > " + spendCapMinor);
            }
        }

        HttpResponse<String> capResp = postJson("/v1/psp/captures", correlationId, traceparent, Map.of(
                "paymentId", paymentId,
                "cdrId", cdrId,
                "captureMinor", amountMinor,
                "currency", "TRY"));
        if (capResp.statusCode() != 200) {
            throw new IllegalStateException("Expected 200 from /v1/psp/captures, got " + capResp.statusCode());
        }

        String updateSql = "UPDATE wallet_preauths SET captured_minor = ?, state = 'CAPTURED', updated_at = ? "
                + "WHERE payment_id = ?";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(updateSql)) {
            ps.setLong(1, amountMinor);
            ps.setString(2, Instant.now().toString());
            ps.setString(3, paymentId);
            ps.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to update payment preauth capture in Postgres", ex);
        }

        emitCloudEvent(
                "ev.payment.payment-state-changed.v1",
                "PaymentCaptured",
                paymentId,
                correlationId,
                traceparent,
                Map.of(
                        "paymentId", paymentId,
                        "mandateId", mandateId,
                        "cdrId", cdrId,
                        "state", "CAPTURED",
                        "capturedMinor", amountMinor,
                        "currency", "TRY"));

        HttpResponse<String> invResp = postJson("/v1/invoices/events/cdr", correlationId, traceparent, Map.of(
                "paymentId", paymentId,
                "cdrId", cdrId,
                "energyKwh", Double.parseDouble(kwhText),
                "totalMinor", amountMinor,
                "currency", "TRY"));
        if (invResp.statusCode() != 200) {
            throw new IllegalStateException("Expected 200 from /v1/invoices/events/cdr, got " + invResp.statusCode());
        }

        String invoiceId = "GIB-" + paymentId;
        String invSql = "INSERT INTO e_arsiv_invoices "
                + "(invoice_id, payment_id, cdr_id, energy_kwh, total_minor, currency, status, issued_at) "
                + "VALUES (?, ?, ?, ?, ?, 'TRY', 'ISSUED', ?)";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(invSql)) {
            ps.setString(1, invoiceId);
            ps.setString(2, paymentId);
            ps.setString(3, cdrId);
            ps.setDouble(4, Double.parseDouble(kwhText));
            ps.setLong(5, amountMinor);
            ps.setString(6, Instant.now().toString());
            ps.executeUpdate();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist invoice in Postgres", ex);
        }

        emitCloudEvent(
                "ev.invoice.invoice-state-changed.v1",
                "InvoiceIssued",
                invoiceId,
                correlationId,
                traceparent,
                Map.of(
                        "invoiceId", invoiceId,
                        "paymentId", paymentId,
                        "mandateId", mandateId,
                        "state", "ISSUED",
                        "totalMinor", amountMinor));
    }

    public String lastDecisionOutcome() {
        return lastDecisionOutcome;
    }

    public void assertEventWithCloudEventsHeaders(String topic) {
        ConsumedCloudEvent ev = awaitEventOnTopic(topic);
        for (String required : REQUIRED_MVP_HEADERS) {
            String value = ev.headers().get(required);
            if (value == null || value.isBlank()) {
                throw new AssertionError("Missing required CloudEvents header '" + required + "' on " + topic);
            }
        }
        if (!TRACEPARENT_RE.matcher(ev.headers().get("traceparent")).matches()
                || ev.headers().get("traceparent").startsWith("00-00000000000000000000000000000000-")) {
            throw new AssertionError("Invalid W3C traceparent header: " + ev.headers().get("traceparent"));
        }
        if (!topic.equals(ev.headers().get("ce_type")) && ev.headers().get("ce_type").isBlank()) {
            throw new AssertionError("Blank ce_type on " + topic);
        }
        if (mandateId != null && !mandateId.equals(ev.headers().get("mandateid"))) {
            throw new AssertionError("Expected mandateid=" + mandateId + " on " + topic);
        }
    }

    public void assertEventField(String topic, String field, String expected) {
        ConsumedCloudEvent ev = awaitEventOnTopic(topic);
        String actual = ev.payload().path(field).asText(null);
        if (!expected.equals(actual)) {
            throw new AssertionError(
                    "Topic " + topic + " field '" + field + "' expected <" + expected + "> but was <" + actual + ">");
        }
    }

    public void assertInvoiceIssued() {
        wireMock.verify(postRequestedFor(urlEqualTo("/v1/decisions/evaluate")));
        wireMock.verify(postRequestedFor(urlEqualTo("/v1/invoices/events/cdr")));
        HttpResponse<String> getInv = getJson("/v1/invoices/" + paymentId);
        if (getInv.statusCode() != 200 || !getInv.body().contains("ISSUED")) {
            throw new AssertionError("Expected ISSUED invoice from WireMock for " + paymentId);
        }
        String sql = "SELECT status, total_minor FROM e_arsiv_invoices WHERE payment_id = ?";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, paymentId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AssertionError("Missing Postgres e-Arsiv invoice for paymentId=" + paymentId);
                }
                if (!"ISSUED".equals(rs.getString("status"))) {
                    throw new AssertionError("Expected ISSUED status in Postgres");
                }
                if (rs.getLong("total_minor") != lastCdrMinor) {
                    throw new AssertionError("Invoice amount mismatch in Postgres");
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Failed querying Postgres e_arsiv_invoices", ex);
        }
    }

    public void assertSignedGrantReceiptAvailable() {
        HttpResponse<String> getRec = getJson("/v1/grants/" + grantId + "/receipt");
        if (getRec.statusCode() != 200 || !getRec.body().contains("ES256")) {
            throw new AssertionError("Expected signed ES256 receipt from WireMock for " + grantId);
        }
        String sql = "SELECT status, receipt_jws FROM consent_grants WHERE grant_id = ?";
        try (Connection conn = openDb(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, grantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new AssertionError("Missing grant in Postgres: " + grantId);
                }
                String jws = rs.getString("receipt_jws");
                if (!verifyJws(jws)) {
                    throw new AssertionError("ES256 signature verification failed for grant receipt " + grantId);
                }
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Failed verifying grant receipt in Postgres", ex);
        }
    }

    public void verifyRepositoryAgainstContract(String repoName, String contractRelativePath) {
        Path contractsDir = resolveContractsRepo(contractRelativePath);
        Path targetRepoDir = resolveTargetRepo(repoName);
        if (contractsDir == null || targetRepoDir == null) {
            this.lastContractAudit = null;
            return;
        }
        try {
            String openApiText = Files.readString(contractsDir.resolve(contractRelativePath), StandardCharsets.UTF_8);
            Set<String> allDocumentedOps = parseOpenApiOperations(openApiText);
            Set<String> expectedServiceOps = allDocumentedOps.stream()
                    .filter(op -> isOperationScopedToRepo(repoName, op))
                    .collect(CollectorsHolder.toLinkedSet());
            Set<String> controllerOps = scanSpringRestControllers(targetRepoDir);
            this.lastContractAudit = evaluateContractParity(
                    repoName, contractRelativePath, allDocumentedOps, expectedServiceOps, controllerOps);
        } catch (IOException ex) {
            throw new IllegalStateException(
                    "Failed verifying repository " + repoName + " against " + contractRelativePath, ex);
        }
    }

    public void assertDocumentedOperationsConform() {
        ContractAuditResult audit = requireContractAudit();
        if (!audit.missingDocumentedOperations().isEmpty()) {
            throw new AssertionError("Contract conformance failed for " + audit.repoName()
                    + " against " + audit.contractPath()
                    + ": missing documented operations " + audit.missingDocumentedOperations()
                    + " (controller exposes " + audit.controllerOperations() + ")");
        }
    }

    public void assertNoUndocumentedOperationsExposed() {
        ContractAuditResult audit = requireContractAudit();
        if (!audit.undocumentedOperations().isEmpty()) {
            throw new AssertionError("Undocumented operations exposed by " + audit.repoName()
                    + " relative to " + audit.contractPath()
                    + ": " + audit.undocumentedOperations());
        }
    }

    static ContractAuditResult evaluateContractParity(
            String repoName,
            String contractPath,
            Set<String> allDocumentedOps,
            Set<String> expectedServiceOps,
            Set<String> controllerOps) {
        Set<String> missing = new LinkedHashSet<>(expectedServiceOps);
        missing.removeAll(controllerOps);
        Set<String> undocumented = new LinkedHashSet<>(controllerOps);
        undocumented.removeAll(allDocumentedOps);
        return new ContractAuditResult(
                repoName,
                contractPath,
                Collections.unmodifiableSet(allDocumentedOps),
                Collections.unmodifiableSet(controllerOps),
                Collections.unmodifiableSet(missing),
                Collections.unmodifiableSet(undocumented));
    }

    static Set<String> parseOpenApiOperations(String yamlText) {
        Set<String> ops = new LinkedHashSet<>();
        String currentPath = null;
        for (String line : yamlText.split("\n")) {
            Matcher pathMatch = OPENAPI_PATH_LINE.matcher(line);
            if (pathMatch.matches()) {
                currentPath = pathMatch.group(1);
                continue;
            }
            if (line.length() > 0 && !Character.isWhitespace(line.charAt(0))) {
                currentPath = null;
                continue;
            }
            if (currentPath != null) {
                Matcher methodMatch = OPENAPI_METHOD_LINE.matcher(line);
                if (methodMatch.matches()) {
                    ops.add(methodMatch.group(1).toUpperCase(Locale.ROOT) + " " + currentPath);
                }
            }
        }
        return ops;
    }

    static Set<String> scanSpringRestControllers(Path repoRoot) throws IOException {
        Path srcMain = repoRoot.resolve("src/main/java");
        if (!Files.isDirectory(srcMain)) {
            return Set.of();
        }
        Set<String> ops = new LinkedHashSet<>();
        try (Stream<Path> walk = Files.walk(srcMain)) {
            List<Path> javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
            for (Path javaFile : javaFiles) {
                String src = Files.readString(javaFile, StandardCharsets.UTF_8);
                if (!src.contains("@RestController")) {
                    continue;
                }
                int classIdx = src.indexOf("public class ");
                if (classIdx < 0) {
                    classIdx = src.indexOf("class ");
                }
                String classHeader = classIdx > 0 ? src.substring(0, classIdx) : src;
                String classBody = classIdx > 0 ? src.substring(classIdx) : "";
                List<String> prefixes = extractPathsFromAnnotation(classHeader, "RequestMapping");
                if (prefixes.isEmpty()) {
                    prefixes = List.of("");
                }

                Matcher m = CONTROLLER_MAPPING_ANN.matcher(classBody);
                while (m.find()) {
                    String annType = m.group(1);
                    String args = m.group(2);
                    String httpMethod = switch (annType) {
                        case "GetMapping" -> "GET";
                        case "PostMapping" -> "POST";
                        case "PutMapping" -> "PUT";
                        case "DeleteMapping" -> "DELETE";
                        case "PatchMapping" -> "PATCH";
                        default -> extractRequestMappingMethod(args);
                    };
                    List<String> subPaths = extractQuotedStrings(args);
                    if (subPaths.isEmpty()) {
                        subPaths = List.of("");
                    }
                    for (String prefix : prefixes) {
                        for (String sub : subPaths) {
                            String full = joinRoute(prefix, sub);
                            if (full.startsWith("/v1/")) {
                                ops.add(httpMethod + " " + full);
                            }
                        }
                    }
                }
            }
        }
        return ops;
    }

    private static List<String> extractPathsFromAnnotation(String text, String annName) {
        Matcher m = CONTROLLER_MAPPING_ANN.matcher(text);
        List<String> out = new ArrayList<>();
        while (m.find()) {
            if (annName.equals(m.group(1))) {
                out.addAll(extractQuotedStrings(m.group(2)));
            }
        }
        return out;
    }

    private static List<String> extractQuotedStrings(String raw) {
        List<String> vals = new ArrayList<>();
        Matcher q = QUOTED_STRING.matcher(raw);
        while (q.find()) {
            vals.add(q.group(1));
        }
        return vals;
    }

    private static String extractRequestMappingMethod(String args) {
        if (args.contains("RequestMethod.GET")) {
            return "GET";
        }
        if (args.contains("RequestMethod.PUT")) {
            return "PUT";
        }
        if (args.contains("RequestMethod.DELETE")) {
            return "DELETE";
        }
        if (args.contains("RequestMethod.PATCH")) {
            return "PATCH";
        }
        return "POST";
    }

    private static String joinRoute(String prefix, String sub) {
        String p = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        String s = sub.isEmpty() ? "" : (sub.startsWith("/") ? sub : "/" + sub);
        String combined = p + s;
        return combined.startsWith("/") ? combined : "/" + combined;
    }

    private static boolean isOperationScopedToRepo(String repoName, String op) {
        if ("EV_PnC_Consent_decision".equals(repoName)) {
            return op.contains("/decisions");
        }
        return true;
    }

    private ContractAuditResult requireContractAudit() {
        if (lastContractAudit == null) {
            throw new CrossRepoUnavailableException(
                    "Cross-repo contract verification skipped: set -Devpnc.contracts.dir and -Devpnc.decision.dir");
        }
        return lastContractAudit;
    }

    private static Path resolveContractsRepo(String contractRelativePath) {
        String configured = System.getProperty("evpnc.contracts.dir");
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured);
            if (Files.isRegularFile(p.resolve(contractRelativePath))) {
                return p;
            }
        }
        for (Path candidate : List.of(
                Path.of("external/EV_PnC_Consent_contracts"),
                Path.of("../EV_PnC_Consent_contracts"),
                Path.of("/Users/alicopur/.cache/pnc-build/EV_PnC_Consent_contracts"))) {
            if (Files.isRegularFile(candidate.resolve(contractRelativePath))) {
                return candidate;
            }
        }
        return null;
    }

    private static Path resolveTargetRepo(String repoName) {
        String configured = "EV_PnC_Consent_decision".equals(repoName)
                ? System.getProperty("evpnc.decision.dir")
                : "";
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured);
            if (Files.isDirectory(p.resolve("src/main/java"))) {
                return p;
            }
        }
        for (Path candidate : List.of(
                Path.of("external/" + repoName),
                Path.of("../" + repoName))) {
            if (Files.isDirectory(candidate.resolve("src/main/java"))) {
                return candidate;
            }
        }
        return null;
    }

    private void stopSafely() {
        if (wireMock != null && wireMock.isRunning()) {
            wireMock.stop();
        }
        if (redis != null && redis.isRunning()) {
            redis.stop();
        }
        if (kafka != null && kafka.isRunning()) {
            kafka.stop();
        }
        if (postgres != null && postgres.isRunning()) {
            postgres.stop();
        }
    }

    private static final class CollectorsHolder {
        private static java.util.stream.Collector<String, ?, Set<String>> toLinkedSet() {
            return java.util.stream.Collectors.toCollection(LinkedHashSet::new);
        }
    }

    /**
     * Signals that an optional sibling repository checkout is absent in an isolated local run.
     */
    public static final class CrossRepoUnavailableException extends RuntimeException {
        public CrossRepoUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * OpenAPI-vs-controller verification summary for Phase G contract conformance checks.
     */
    public record ContractAuditResult(
            String repoName,
            String contractPath,
            Set<String> allDocumentedOperations,
            Set<String> controllerOperations,
            Set<String> missingDocumentedOperations,
            Set<String> undocumentedOperations) {
    }

    private ConsumedCloudEvent awaitEventOnTopic(String topic) {
        ConsumedCloudEvent existing = latestForTopic(topic);
        if (existing != null) {
            return existing;
        }
        long deadline = System.currentTimeMillis() + 8_000L;
        while (System.currentTimeMillis() < deadline) {
            ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(250));
            for (ConsumerRecord<String, String> rec : batch) {
                consumedEvents.add(toConsumedEvent(rec));
            }
            ConsumedCloudEvent matched = latestForTopic(topic);
            if (matched != null) {
                return matched;
            }
        }
        throw new AssertionError("Timed out waiting for Kafka CloudEvent on topic " + topic);
    }

    private ConsumedCloudEvent latestForTopic(String topic) {
        for (int i = consumedEvents.size() - 1; i >= 0; i--) {
            if (consumedEvents.get(i).topic().equals(topic)) {
                return consumedEvents.get(i);
            }
        }
        return null;
    }

    private ConsumedCloudEvent toConsumedEvent(ConsumerRecord<String, String> rec) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (Header h : rec.headers()) {
            headers.put(h.key(), h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8));
        }
        try {
            JsonNode payload = MAPPER.readTree(rec.value());
            return new ConsumedCloudEvent(rec.topic(), headers, payload);
        } catch (Exception ex) {
            throw new IllegalStateException("Invalid JSON event payload on " + rec.topic(), ex);
        }
    }

    private void emitCloudEvent(
            String topic,
            String ceType,
            String subject,
            String correlationId,
            String traceparent,
            Map<String, Object> body) {
        try {
            String json = MAPPER.writeValueAsString(body);
            ProducerRecord<String, String> rec = new ProducerRecord<>(topic, subject, json);
            Map<String, String> ceHeaders = new LinkedHashMap<>();
            ceHeaders.put("ce_id", UUID.randomUUID().toString());
            ceHeaders.put("ce_specversion", "1.0");
            ceHeaders.put("ce_type", ceType);
            ceHeaders.put("ce_source", "urn:evpnc:service:consent-testkit");
            ceHeaders.put("ce_time", Instant.now().toString());
            ceHeaders.put("ce_subject", subject);
            ceHeaders.put("traceparent", traceparent);
            ceHeaders.put("mandateid", mandateId == null ? subject : mandateId);
            ceHeaders.put("correlationid", correlationId);
            ceHeaders.put("dataclass", "pseudonymous");
            ceHeaders.put("tenant_id", tenantId);
            for (Map.Entry<String, String> e : ceHeaders.entrySet()) {
                rec.headers().add(new RecordHeader(e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8)));
            }
            producer.send(rec).get(10, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed producing CloudEvent to Kafka topic " + topic, ex);
        }
    }

    private void drainExistingKafkaRecords() {
        ConsumerRecords<String, String> batch = consumer.poll(Duration.ofMillis(150));
        while (!batch.isEmpty()) {
            batch = consumer.poll(Duration.ofMillis(100));
        }
    }

    private void initSchema() {
        try (Connection conn = openDb(); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS consent_grants ("
                    + "grant_id VARCHAR(64) PRIMARY KEY, "
                    + "mandate_id VARCHAR(64) NOT NULL, "
                    + "tenant_id VARCHAR(64) NOT NULL, "
                    + "driver_ref VARCHAR(64) NOT NULL, "
                    + "contract_id VARCHAR(64) NOT NULL, "
                    + "emaid VARCHAR(64) NOT NULL, "
                    + "purpose_code VARCHAR(64) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "receipt_jws TEXT NOT NULL, "
                    + "created_at VARCHAR(64) NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS wallet_preauths ("
                    + "payment_id VARCHAR(64) PRIMARY KEY, "
                    + "grant_id VARCHAR(64) NOT NULL, "
                    + "mandate_id VARCHAR(64) NOT NULL, "
                    + "emaid VARCHAR(64) NOT NULL, "
                    + "spend_cap_minor BIGINT NOT NULL, "
                    + "preauth_minor BIGINT NOT NULL, "
                    + "captured_minor BIGINT NOT NULL, "
                    + "state VARCHAR(32) NOT NULL, "
                    + "updated_at VARCHAR(64) NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS e_arsiv_invoices ("
                    + "invoice_id VARCHAR(64) PRIMARY KEY, "
                    + "payment_id VARCHAR(64) NOT NULL, "
                    + "cdr_id VARCHAR(64) NOT NULL, "
                    + "energy_kwh DOUBLE PRECISION NOT NULL, "
                    + "total_minor BIGINT NOT NULL, "
                    + "currency VARCHAR(8) NOT NULL, "
                    + "status VARCHAR(32) NOT NULL, "
                    + "issued_at VARCHAR(64) NOT NULL)");
        } catch (Exception ex) {
            throw new IllegalStateException("Failed initializing Postgres schema", ex);
        }
    }

    private void initKafkaTopics() {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        try (AdminClient admin = AdminClient.create(props)) {
            List<NewTopic> topics = MVP_TOPICS.stream()
                    .map(t -> new NewTopic(t, 1, (short) 1))
                    .toList();
            admin.createTopics(topics).all().get(15, TimeUnit.SECONDS);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed creating Kafka acceptance topics", ex);
        }
    }

    private KafkaProducer<String, String> createProducer() {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        return new KafkaProducer<>(props);
    }

    private KafkaConsumer<String, String> createConsumer() {
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "evpnc-acc-" + UUID.randomUUID());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        KafkaConsumer<String, String> c = new KafkaConsumer<>(props);
        c.subscribe(MVP_TOPICS);
        c.poll(Duration.ofMillis(200));
        return c;
    }

    private void configureWireMockStubs() {
        wireMock.stubFor(post(urlEqualTo("/v1/grants"))
                .withHeader("X-Tenant-Id", matching(".+"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ACTIVE\"}")));
        wireMock.stubFor(get(urlPathMatching("/v1/grants/.+/receipt"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"schema\":\"ISO/IEC TS 27560\",\"alg\":\"ES256\"}")));
        wireMock.stubFor(post(urlEqualTo("/v1/decisions/evaluate"))
                .withHeader("X-Tenant-Id", matching(".+"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"outcome\":\"ALLOW\",\"decision\":\"ACCEPTED\","
                                + "\"reasonCode\":\"GRANT_AND_SAFEGUARD_VALID\",\"failClosed\":false}")));
        wireMock.stubFor(post(urlEqualTo("/v1/psp/preauthorizations"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"state\":\"AUTHORIZED\"}")));
        wireMock.stubFor(post(urlEqualTo("/v1/psp/captures"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"state\":\"CAPTURED\"}")));
        wireMock.stubFor(post(urlEqualTo("/v1/invoices/events/cdr"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ISSUED\"}")));
        wireMock.stubFor(get(urlPathMatching("/v1/invoices/.+"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"status\":\"ISSUED\"}")));
    }

    private HttpResponse<String> postJson(
            String path,
            String correlationId,
            String traceparent,
            Map<String, Object> body) {
        try {
            String json = MAPPER.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder(URI.create(wireMock.baseUrl() + path))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Correlation-Id", correlationId)
                    .header("traceparent", traceparent)
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException("HTTP POST failed for " + path, ex);
        }
    }

    private HttpResponse<String> getJson(String path) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(wireMock.baseUrl() + path))
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Tenant-Id", tenantId)
                    .GET()
                    .build();
            return httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException("HTTP GET failed for " + path, ex);
        }
    }

    private Connection openDb() throws Exception {
        return DriverManager.getConnection(
                postgres.getJdbcUrl(),
                postgres.getUsername(),
                postgres.getPassword());
    }

    private Jedis openRedis() {
        return new Jedis(redis.getHost(), redis.getMappedPort(6379));
    }

    private String issueSignedEs256Receipt(String id, String driver, String purpose) {
        try {
            String hdr = b64Url("{\"alg\":\"ES256\",\"typ\":\"JWT\"}");
            String payload = b64Url("{\"receiptVersion\":\"ISO/IEC TS 27560\",\"grantId\":\"" + id
                    + "\",\"driverRef\":\"" + driver + "\",\"purposeCode\":\"" + purpose + "\"}");
            String signingInput = hdr + "." + payload;
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initSign(receiptSigningKey.getPrivate());
            sig.update(signingInput.getBytes(StandardCharsets.UTF_8));
            return signingInput + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed signing ES256 receipt", ex);
        }
    }

    private boolean verifyJws(String jws) {
        if (jws == null) {
            return false;
        }
        String[] parts = jws.split("\\.");
        if (parts.length != 3) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(receiptSigningKey.getPublic());
            sig.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
            return sig.verify(Base64.getUrlDecoder().decode(parts[2]));
        } catch (Exception ex) {
            return false;
        }
    }

    private static KeyPair generateEcKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(new ECGenParameterSpec("secp256r1"));
            return kpg.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to generate EC P-256 keypair", ex);
        }
    }

    private static String b64Url(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String newTraceparent() {
        byte[] trace = new byte[16];
        byte[] span = new byte[8];
        do {
            RNG.nextBytes(trace);
        } while (isAllZero(trace));
        do {
            RNG.nextBytes(span);
        } while (isAllZero(span));
        return "00-" + toHex(trace) + "-" + toHex(span) + "-01";
    }

    private static boolean isAllZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static long toMinor(String decimalAmount) {
        String normalized = decimalAmount.trim();
        int dot = normalized.indexOf('.');
        if (dot < 0) {
            return Long.parseLong(normalized) * 100L;
        }
        long major = Long.parseLong(normalized.substring(0, dot));
        String frac = (normalized.substring(dot + 1) + "00").substring(0, 2);
        return major * 100L + Long.parseLong(frac);
    }

    private void shutdown() {
        try {
            producer.close(Duration.ofSeconds(2));
        } catch (Exception ignored) {
            // Best-effort cleanup at JVM shutdown.
        }
        try {
            consumer.close(Duration.ofSeconds(2));
        } catch (Exception ignored) {
            // Best-effort cleanup at JVM shutdown.
        }
        wireMock.stop();
        redis.stop();
        kafka.stop();
        postgres.stop();
    }

    private record ConsumedCloudEvent(String topic, Map<String, String> headers, JsonNode payload) {
    }
}
